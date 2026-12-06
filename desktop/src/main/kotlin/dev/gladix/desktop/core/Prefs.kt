package dev.gladix.desktop.core

import dev.brahmkshatriya.echo.common.settings.Settings
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Root folder for all app data: %APPDATA%/Gladix on Windows.
 */
object AppPaths {
    val root: File = run {
        val appData = System.getenv("APPDATA")
        val base = if (appData != null) File(appData) else File(System.getProperty("user.home"))
        File(base, "Gladix").apply { mkdirs() }
    }

    val downloads: File = File(root, "downloads").apply { mkdirs() }
    val cache: File = File(root, "audio_cache").apply { mkdirs() }
    val images: File = File(root, "images").apply { mkdirs() }

    val settingsFile = File(root, "settings.properties")
    val userFile = File(root, "user.json")
    val historyFile = File(root, "history.json")
    val queueFile = File(root, "queue.json")
    val downloadsFile = File(root, "downloads.json")
}

val AppJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    prettyPrint = true
}

/**
 * [Settings] implementation backed by a plain java.util.Properties file.
 * Everything is stored as a String; typed getters convert on read.
 */
class PrefsSettings(val file: File = AppPaths.settingsFile) : Settings {

    private val props = java.util.Properties()
    private val lock = Any()

    init {
        load()
    }

    private fun load() {
        if (!file.exists()) return
        file.inputStream().use { props.load(it) }
    }

    private fun save() {
        val bytes = ByteArrayOutputStream().use { out ->
            props.store(out, "Gladix settings")
            out.toByteArray()
        }
        atomicWriteBytes(file, bytes)
        CredentialVault.restrictOwnerOnly(file)
    }

    private fun set(key: String, value: String?) {
        synchronized(lock) {
            if (value == null) props.remove(key) else props[key] = value
            save()
        }
    }

    private fun raw(key: String): String? = synchronized(lock) { props.getProperty(key) }

    override fun getString(key: String): String? = raw(key)
    override fun putString(key: String, value: String?) = set(key, value)

    override fun getStringSet(key: String): Set<String>? =
        raw(key)?.let { if (it.isEmpty()) emptySet() else it.split(SET_SEPARATOR).toSet() }

    override fun putStringSet(key: String, value: Set<String>?) =
        set(key, value?.joinToString(SET_SEPARATOR))

    override fun getInt(key: String): Int? = raw(key)?.toIntOrNull()
    override fun putInt(key: String, value: Int?) = set(key, value?.toString())

    override fun getBoolean(key: String): Boolean? = raw(key)?.toBooleanStrictOrNull()
    override fun putBoolean(key: String, value: Boolean?) = set(key, value?.toString())

    /** Reads a string, falling back to [fallback] when the key is unset. */
    fun getStringOrDefault(key: String, fallback: String): String = raw(key) ?: fallback

    companion object {
        private const val SET_SEPARATOR = "\u0001"

        const val KEY_QUALITY = "desktop_quality"
        const val QUALITY_FLAC = "flac"
        const val QUALITY_320 = "320"
        const val QUALITY_128 = "128"

        const val KEY_VOLUME = "desktop_volume"
        const val KEY_REPEAT = "desktop_repeat"
        const val KEY_SHUFFLE = "desktop_shuffle"
        const val KEY_LOGGING = "log"
        const val KEY_IMAGE_QUALITY = "image_quality"
        const val KEY_COUNTRY = "country"
        const val KEY_LANGUAGE = "lang"
        const val KEY_PROXY = "proxy"
        const val KEY_SEARCH_HISTORY = "history"
        const val KEY_MEDIA_SESSION = "desktop_media_session"
        const val KEY_MEDIA_KEYS = "desktop_media_keys"

        /** Folder the download button writes into; empty means the app data folder. */
        const val KEY_DOWNLOAD_DIR = "desktop_download_dir"

        /** Discord Rich Presence (`1` = on). */
        const val KEY_DISCORD_PRESENCE = "desktop_discord_presence"

        /** Discord application id used for the Rich Presence activity. */
        const val KEY_DISCORD_CLIENT_ID = "desktop_discord_client_id"

        /**
         * The Gladix Discord application. Shipped as the default so Rich
         * Presence works out of the box; the Settings field still overrides it.
         */
        const val DEFAULT_DISCORD_CLIENT_ID = "1568916440348627056"

        /** Automatic update check against GitHub Releases. */
        const val KEY_UPDATE_CHECK = "desktop_update_check"

        /** Music audio cache size in Megabytes (MB). 0 means disabled. */
        const val KEY_CACHE_SIZE_MB = "desktop_cache_size_mb"
        const val DEFAULT_CACHE_SIZE_MB = 1024

        /** UI language of the app itself (`cs`/`en`), not the Deezer content language. */
        const val KEY_UI_LANG = "desktop_ui_lang"

        /** Colour scheme of the app: [THEME_SYSTEM], [THEME_DARK] or [THEME_LIGHT]. */
        const val KEY_THEME = "desktop_theme"
        const val THEME_SYSTEM = "system"
        const val THEME_DARK = "dark"
        const val THEME_LIGHT = "light"

        /** `desktop_sort_field_<scope>`: sort field of one track list (album, playlist, queue...). */
        const val KEY_SORT_FIELD_PREFIX = "desktop_sort_field_"

        /** `desktop_sort_reversed_<scope>`: whether that list is shown reversed. */
        const val KEY_SORT_REVERSED_PREFIX = "desktop_sort_reversed_"
    }
}

/** Small helper for the JSON files that hold app data. */
inline fun <reified T> readJsonFile(file: File, default: T): T {
    if (!file.exists()) return default
    return runCatching { AppJson.decodeFromString<T>(file.readText()) }.getOrDefault(default)
}

fun atomicWriteBytes(file: File, bytes: ByteArray) {
    val parent = file.parentFile?.apply { mkdirs() }
    val tmp = File.createTempFile(file.name, ".tmp", parent)
    try {
        tmp.writeBytes(bytes)
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    } catch (t: Throwable) {
        runCatching { tmp.delete() }
        throw t
    }
}

fun atomicWriteText(file: File, text: String) {
    atomicWriteBytes(file, text.toByteArray(Charsets.UTF_8))
}

inline fun <reified T> writeJsonFile(file: File, value: T) {
    runCatching {
        atomicWriteText(file, AppJson.encodeToString(value))
    }
}