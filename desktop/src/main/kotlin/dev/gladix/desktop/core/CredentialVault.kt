package dev.gladix.desktop.core

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.Base64

/**
 * Protects stored user session JSON using Windows DPAPI (`CryptProtectData`)
 * when running on Windows, and restricts file permissions to the owner on POSIX
 * filesystems.
 */
object CredentialVault {

    private const val DPAPI_PREFIX = "DPAPI:"
    private const val CRYPTPROTECT_UI_FORBIDDEN = 0x1

    internal val isWindows: Boolean =
        System.getProperty("os.name").orEmpty().lowercase().contains("win")

    @Structure.FieldOrder("cbData", "pbData")
    class DataBlob : Structure() {
        @JvmField var cbData: Int = 0
        @JvmField var pbData: Pointer? = null
    }

    private interface Crypt32 : Library {
        fun CryptProtectData(
            pDataIn: DataBlob,
            szDataDescr: Pointer?,
            pOptionalEntropy: Pointer?,
            pvReserved: Pointer?,
            pPromptStruct: Pointer?,
            dwFlags: Int,
            pDataOut: DataBlob
        ): Boolean

        fun CryptUnprotectData(
            pDataIn: DataBlob,
            ppszDataDescr: Pointer?,
            pOptionalEntropy: Pointer?,
            pvReserved: Pointer?,
            pPromptStruct: Pointer?,
            dwFlags: Int,
            pDataOut: DataBlob
        ): Boolean
    }

    private interface Kernel32 : Library {
        fun LocalFree(hMem: Pointer?): Pointer?
    }

    private val crypt32 by lazy { Native.load("crypt32", Crypt32::class.java) }
    private val kernel32 by lazy { Native.load("kernel32", Kernel32::class.java) }

    fun protect(bytes: ByteArray): ByteArray {
        check(isWindows) { "DPAPI is only supported on Windows" }
        val inMem = if (bytes.isEmpty()) Memory(1) else Memory(bytes.size.toLong()).apply {
            write(0, bytes, 0, bytes.size)
        }
        val inBlob = DataBlob().apply {
            cbData = bytes.size
            pbData = if (bytes.isEmpty()) null else inMem
        }
        val outBlob = DataBlob()
        try {
            val ok = crypt32.CryptProtectData(
                inBlob, null, null, null, null, CRYPTPROTECT_UI_FORBIDDEN, outBlob
            )
            if (!ok) {
                error("CryptProtectData failed (error ${Native.getLastError()})")
            }
            val ptr = outBlob.pbData ?: return ByteArray(0)
            return ptr.getByteArray(0, outBlob.cbData)
        } finally {
            outBlob.pbData?.let { kernel32.LocalFree(it) }
            inMem.close()
        }
    }

    fun unprotect(bytes: ByteArray): ByteArray {
        check(isWindows) { "DPAPI is only supported on Windows" }
        val inMem = if (bytes.isEmpty()) Memory(1) else Memory(bytes.size.toLong()).apply {
            write(0, bytes, 0, bytes.size)
        }
        val inBlob = DataBlob().apply {
            cbData = bytes.size
            pbData = if (bytes.isEmpty()) null else inMem
        }
        val outBlob = DataBlob()
        try {
            val ok = crypt32.CryptUnprotectData(
                inBlob, null, null, null, null, CRYPTPROTECT_UI_FORBIDDEN, outBlob
            )
            if (!ok) {
                error("CryptUnprotectData failed (error ${Native.getLastError()})")
            }
            val ptr = outBlob.pbData ?: return ByteArray(0)
            return ptr.getByteArray(0, outBlob.cbData)
        } finally {
            outBlob.pbData?.let { kernel32.LocalFree(it) }
            inMem.close()
        }
    }

    fun encodeUserJson(plainJson: String): String {
        if (!isWindows) return plainJson
        val encrypted = protect(plainJson.toByteArray(Charsets.UTF_8))
        return DPAPI_PREFIX + Base64.getEncoder().encodeToString(encrypted)
    }

    fun decodeUserJson(stored: String): String {
        val trimmed = stored.trim()
        if (!trimmed.startsWith(DPAPI_PREFIX)) return stored
        val encoded = trimmed.removePrefix(DPAPI_PREFIX)
        val raw = Base64.getDecoder().decode(encoded)
        return String(unprotect(raw), Charsets.UTF_8)
    }

    fun isEncrypted(stored: String): Boolean = stored.trimStart().startsWith(DPAPI_PREFIX)

    fun restrictOwnerOnly(file: File) {
        if (isWindows || !file.exists()) return
        runCatching {
            val perms = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
            Files.setPosixFilePermissions(file.toPath(), perms)
        }
    }
}
