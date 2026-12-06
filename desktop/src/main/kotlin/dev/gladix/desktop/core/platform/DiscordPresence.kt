package dev.gladix.desktop.core.platform

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.brahmkshatriya.echo.common.models.Track
import dev.gladix.desktop.core.AppVersion
import dev.gladix.desktop.core.player.RepeatMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Discord Rich Presence over the local Discord IPC socket.
 *
 * Discord does not accept this over HTTP: the desktop client creates a named
 * pipe (`\\.\pipe\discord-ipc-N` on Windows, a unix socket elsewhere) and every
 * message is a binary frame — a 32 bit little endian opcode, a 32 bit little
 * endian length, then that many bytes of UTF-8 JSON. The pipe is full duplex:
 * the handshake answer and every error arrive as frames in the other direction,
 * so a reader thread drains them (an undrained pipe eventually blocks writes).
 *
 * Opcodes used here:
 *  - `0` handshake, sent once with our application id;
 *  - `1` frame, carrying `SET_ACTIVITY`;
 *  - `3` close, which Discord sends when it rejects us (wrong id, etc.);
 *  - `4` ping / `5` pong.
 *
 * Everything is best effort. Discord being closed, the pipe already taken, or a
 * rate limit are normal states and never surface in the player — the presence
 * simply does not update until the next retry.
 *
 * @param clientId supplies the Discord application id; reading it lazily keeps
 *   a changed id in Settings working without rebuilding the sink.
 */
class DiscordPresence(
    private val scope: CoroutineScope,
    private val clientId: () -> String
) : SystemMediaSink {

    /** What Discord is told, in the shape the presence needs. */
    private data class Activity(
        val title: String,
        val artist: String,
        val album: String?,
        val playing: Boolean,
        val durationMs: Long,
        /** Wall clock time the reported position belongs to. */
        val positionAnchor: Long,
        val positionMs: Long
    )

    private var job: Job? = null

    @Volatile
    private var enabled = false

    @Volatile
    private var activity: Activity? = null

    /** Signature of the last activity Discord acknowledged, for change detection. */
    @Volatile
    private var pushedSignature: String? = null

    private var lastPushAt = 0L

    /** True while a handshake completed and the pipe is still open. */
    var isConnected by mutableStateOf(false)
        private set

    /** Last protocol error Discord reported, for the settings screen. */
    var lastError by mutableStateOf<String?>(null)
        private set

    // ------------------------------------------------------------ lifecycle

    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (value) start() else stop()
    }

    private fun start() {
        if (job != null) return
        job = scope.launch(Dispatchers.IO) {
            var backoff = 5_000L
            while (isActive && enabled) {
                val stayed = runCatching { serve() }.getOrDefault(false)
                if (!enabled || !isActive) break
                // A short-lived connection usually means Discord is not running
                // yet; back off so a closed Discord costs nothing.
                if (stayed) {
                    backoff = 5_000L
                } else {
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(60_000L)
                }
            }
        }
    }

    private fun stop() {
        job?.cancel()
        job = null
        runCatching { currentChannel?.close() }
        currentChannel = null
        activity = null
        pushedSignature = null
        isConnected = false
    }

    // ------------------------------------------------------- SystemMediaSink

    override fun onTrackChanged(track: Track?, isPlaying: Boolean) {
        if (!enabled) return
        if (track == null) {
            activity = null
            return
        }
        activity = Activity(
            title = track.title,
            artist = track.artists.joinToString(", ") { it.name },
            album = track.album?.title,
            playing = isPlaying,
            durationMs = track.duration ?: 0L,
            positionAnchor = System.currentTimeMillis(),
            positionMs = 0L
        )
    }

    override fun onPlayingChanged(isPlaying: Boolean) {
        if (!enabled) return
        val current = activity ?: return
        activity = current.copy(
            playing = isPlaying,
            positionAnchor = System.currentTimeMillis()
        )
    }

    override fun onPositionChanged(positionMs: Long, durationMs: Long) {
        if (!enabled) return
        val current = activity ?: return
        activity = current.copy(
            positionMs = positionMs,
            durationMs = durationMs,
            positionAnchor = System.currentTimeMillis()
        )
    }

    override fun onModesChanged(shuffle: Boolean, repeat: RepeatMode) = Unit

    override fun close() = stop()

    // ---------------------------------------------------------------- wire

    internal interface IpcTransport : Closeable {
        fun read(buf: ByteArray, off: Int, len: Int): Int
        fun write(bytes: ByteArray)
    }

    private class WindowsPipeTransport(private val raf: RandomAccessFile) : IpcTransport {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = raf.read(buf, off, len)
        override fun write(bytes: ByteArray) {
            synchronized(this) { raf.write(bytes) }
        }
        override fun close() = raf.close()
    }

    private class UnixSocketTransport(private val ch: SocketChannel) : IpcTransport {
        override fun read(buf: ByteArray, off: Int, len: Int): Int = ch.read(ByteBuffer.wrap(buf, off, len))
        override fun write(bytes: ByteArray) {
            synchronized(this) {
                val bb = ByteBuffer.wrap(bytes)
                while (bb.hasRemaining()) ch.write(bb)
            }
        }
        override fun close() = ch.close()
    }

    /**
     * Connects to the first free Discord pipe and pushes activity changes until
     * the connection drops. Returns true when it stayed connected for a while,
     * which the caller uses to decide whether to back off.
     */
    private suspend fun serve(): Boolean {
        val id = clientId().trim()
        if (id.isEmpty() || id == "0") return false

        val channel = openPipe() ?: return false
        val startedAt = System.currentTimeMillis()
        val alive = AtomicBoolean(true)
        lastError = null

        try {
            write(channel, 0, buildJsonObject {
                put("v", 1)
                put("client_id", id)
            }.toString())
            pushedSignature = null

            // Drains whatever Discord sends. Without it the pipe buffer fills up
            // after enough SET_ACTIVITY responses and writes start blocking.
            val reader = Thread({
                runCatching { readLoop(channel, alive) }
                alive.set(false)
            }, "gladix-discord-read").apply { isDaemon = true }
            reader.start()
            while (enabled && alive.get()) {
                val current = activity
                if (current == null) {
                    if (pushedSignature != null) {
                        clearActivity(channel)
                    }
                } else {
                    val signature = signatureOf(current)
                    val now = System.currentTimeMillis()
                    // Discord rate limits SET_ACTIVITY to 5 updates per 20 s.
                    if (signature != pushedSignature && now - lastPushAt >= 4_000) {
                        pushActivity(channel, current)
                        pushedSignature = signature
                        lastPushAt = now
                    }
                }
                delay(2_000)
            }
            alive.set(false)
            return System.currentTimeMillis() - startedAt > 10_000
        } catch (t: Throwable) {
            // A broken pipe is the normal "Discord closed" signal.
            return false
        } finally {
            alive.set(false)
            isConnected = false
            currentChannel = null
            runCatching { channel.close() }
        }
    }

    /** Reads frames from Discord until the pipe closes. */
    private fun readLoop(channel: IpcTransport, alive: AtomicBoolean) {
        val header = ByteArray(8)
        while (enabled && alive.get()) {
            if (!readFully(channel, header)) return
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val opcode = buffer.int
            val length = buffer.int
            if (length < 0 || length > (1 shl 20)) return
            val payload = ByteArray(length)
            if (!readFully(channel, payload)) return
            handleFrame(channel, opcode, String(payload, Charsets.UTF_8))
        }
    }

    private fun readFully(channel: IpcTransport, target: ByteArray): Boolean {
        var offset = 0
        while (offset < target.size) {
            val read = channel.read(target, offset, target.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    internal fun handleFrame(channel: IpcTransport, opcode: Int, payload: String) {
        when (opcode) {
            // READY: the handshake was accepted.
            1 -> {
                val json = parse(payload) ?: return
                if (json.string("cmd") == "DISPATCH" && json.string("evt") == "READY") {
                    isConnected = true
                }
            }
            // Discord closes the connection and explains why.
            3 -> {
                lastError = parse(payload)?.string("message") ?: payload.take(200)
                isConnected = false
            }
            // Server ping; answer with opcode 5 (PONG) so Discord keeps the session alive.
            4 -> runCatching {
                write(channel, 5, payload)
            }

            else -> Unit
        }
    }

    /** Changes that require a new SET_ACTIVITY; elapsed time is not one. */
    private fun signatureOf(a: Activity): String =
        "${a.title}|${a.artist}|${a.playing}|${a.durationMs}"

    private fun pushActivity(channel: IpcTransport, a: Activity) {
        // Discord renders the elapsed time itself from these timestamps, which
        // is why the position anchor matters and positions are not re-sent.
        val start = a.positionAnchor - a.positionMs
        val json = buildJsonObject {
            put("cmd", "SET_ACTIVITY")
            putJsonObject("args") {
                put("pid", ProcessHandle.current().pid())
                putJsonObject("activity") {
                    put("details", a.title.take(128))
                    put("state", a.artist.take(128).ifBlank { "Gladix" })
                    put("instance", false)
                    putJsonObject("assets") {
                        put("large_image", "gladix")
                        put("large_text", (a.album ?: AppVersion.NAME).take(128))
                    }
                    if (a.durationMs > 0) {
                        putJsonObject("timestamps") {
                            put("start", start)
                            put("end", start + a.durationMs)
                        }
                    }
                }
            }
            put("nonce", java.util.UUID.randomUUID().toString())
        }
        write(channel, 1, json.toString())
    }

    private fun clearActivity(channel: IpcTransport) {
        val json = buildJsonObject {
            put("cmd", "SET_ACTIVITY")
            putJsonObject("args") {
                put("pid", ProcessHandle.current().pid())
                put("activity", JsonNull)
            }
            put("nonce", java.util.UUID.randomUUID().toString())
        }
        write(channel, 1, json.toString())
        pushedSignature = null
    }

    private fun write(channel: IpcTransport, opcode: Int, payload: String) {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        val header = ByteBuffer.allocate(8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(opcode)
            .putInt(bytes.size)
            .array()
        // One write keeps header and body adjacent from Discord's point of view.
        channel.write(header + bytes)
    }

    /** Active transport so [stop] can close it immediately. */
    @Volatile
    private var currentChannel: IpcTransport? = null

    private fun parse(payload: String): JsonObject? =
        runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull()

    private fun JsonObject.string(key: String): String? =
        runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull()

    /** The pipe Discord listens on: `discord-ipc-0` … `discord-ipc-9`. */
    private fun openPipe(): IpcTransport? {
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        for (index in 0..9) {
            val path = pipePath(index, isWindows) ?: continue
            val transport: IpcTransport? = runCatching {
                if (isWindows) {
                    WindowsPipeTransport(RandomAccessFile(path, "rw"))
                } else {
                    UnixSocketTransport(SocketChannel.open(UnixDomainSocketAddress.of(path)))
                }
            }.getOrNull()
            if (transport != null) {
                currentChannel = transport
                return transport
            }
        }
        currentChannel = null
        return null
    }

    private fun pipePath(index: Int, isWindows: Boolean): String? {
        if (isWindows) return "\\\\.\\pipe\\discord-ipc-$index"
        val base = System.getenv("XDG_RUNTIME_DIR")
            ?: System.getenv("TMPDIR")
            ?: System.getenv("TMP")
            ?: System.getenv("TEMP")
            ?: "/tmp"
        return File(base, "discord-ipc-$index").absolutePath
    }
}
