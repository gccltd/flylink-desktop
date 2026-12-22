package com.flylink.desktop.account

import com.flylink.shared.core.account.NodePrefs
import com.flylink.shared.core.account.SecureSessionStore
import com.flylink.shared.core.account.StoredSession
import com.flylink.shared.core.account.StoredCommerceIntent
import com.flylink.shared.core.account.StoredSubLink
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Windows DPAPI-backed secure store (CryptProtectData /
 * CryptUnprotectData, current-user scope, UI forbidden, app entropy).
 *
 * The refresh token and node preferences only ever touch disk as DPAPI
 * blobs under %APPDATA%\FlyLink. There is no plaintext fallback: on a
 * non-Windows host, or when DPAPI fails, [create] returns the in-memory
 * store and the UI says so honestly. Real-machine proof on Yi's PC is
 * still outstanding; the Windows CI runner exercises the round-trip.
 */
class DpapiSecureSessionStore(
    private val dir: File = defaultDir(),
    private val protect: (ByteArray) -> ByteArray = ::dpapiProtect,
    private val unprotect: (ByteArray) -> ByteArray = ::dpapiUnprotect,
) : SecureSessionStore {

    override val persistentAvailable: Boolean = true
    override val protectionLabel: String = "本机安全存储（仅当前用户）"

    private val sessionFile get() = File(dir, "session.dpapi")
    private val prefsFile get() = File(dir, "node-prefs.dpapi")
    // Subscription-link mode: independent files so account logout
    // and link clearing never touch each other.
    private val subLinkFile get() = File(dir, "sub-link.dpapi")
    private val subLinkPrefsFile get() = File(dir, "sub-link-prefs.dpapi")
    private val markerFile get() = File(dir, "logged-out.marker")
    // Money-write idempotency intents: account-scoped keys only,
    // no codes/emails (fingerprints), DPAPI like the session.
    private val commerceIntentsFile get() = File(dir, "commerce-intents.dpapi")

    override fun loadSession(): StoredSession? =
        readDecrypted(sessionFile)?.let { StoredSession.decode(it) }

    override fun saveSession(session: StoredSession) {
        writeEncrypted(sessionFile, session.encode())
        // A fresh remembered login supersedes any logout tombstone.
        // If the marker cannot be removed this throws and the caller
        // warns instead of promising a remembered login.
        deleteVerified(markerFile)
    }

    override fun hasStoredSession(): Boolean = sessionFile.isFile

    override fun hasStoredNodePrefs(): Boolean = prefsFile.isFile

    override fun markLoggedOut() {
        dir.mkdirs()
        // Timestamp only — no account data. Written before clearing
        // so a locked session file cannot resurrect the old account.
        markerFile.writeText(System.currentTimeMillis().toString())
    }

    override fun isLoggedOut(): Boolean = markerFile.isFile

    override fun clearLoggedOutMarker() {
        deleteVerified(markerFile)
    }

    override fun clearSession() {
        deleteVerified(sessionFile)
    }

    override fun loadNodePrefs(): NodePrefs? =
        readDecrypted(prefsFile)?.let { NodePrefs.decode(it) }

    override fun saveNodePrefs(prefs: NodePrefs) {
        writeEncrypted(prefsFile, prefs.encode())
    }

    override fun clearNodePrefs() {
        deleteVerified(prefsFile)
    }

    override fun loadSubLink(): StoredSubLink? =
        readDecrypted(subLinkFile)?.let { StoredSubLink.decode(it) }

    override fun saveSubLink(link: StoredSubLink) {
        writeEncrypted(subLinkFile, link.encode())
    }

    override fun clearSubLink() {
        deleteVerified(subLinkFile)
    }

    override fun hasStoredSubLink(): Boolean = subLinkFile.isFile

    override fun loadSubLinkNodePrefs(): NodePrefs? =
        readDecrypted(subLinkPrefsFile)?.let { NodePrefs.decode(it) }

    override fun saveSubLinkNodePrefs(prefs: NodePrefs) {
        writeEncrypted(subLinkPrefsFile, prefs.encode())
    }

    override fun clearSubLinkNodePrefs() {
        deleteVerified(subLinkPrefsFile)
    }

    override fun loadCommerceIntents(): List<StoredCommerceIntent> =
        readDecrypted(commerceIntentsFile)
            ?.let { StoredCommerceIntent.decodeAll(it) } ?: emptyList()

    override fun saveCommerceIntents(intents: List<StoredCommerceIntent>) {
        if (intents.isEmpty()) {
            deleteVerified(commerceIntentsFile)
        } else {
            writeEncrypted(
                commerceIntentsFile,
                StoredCommerceIntent.encodeAll(intents),
            )
        }
    }

    private fun readDecrypted(file: File): String? {
        if (!file.isFile) return null
        // IO read failure (locked / sharing violation) propagates:
        // unreadable is not the same as absent.
        val blob = file.readBytes()
        return try {
            val plain = unprotect(blob)
            try {
                String(plain, Charsets.UTF_8)
            } finally {
                plain.fill(0)
            }
        } catch (_: Exception) {
            // Corrupt / foreign-user blob: fail closed, drop it so the
            // next launch does not retry a dead session forever.
            deleteQuietly(file)
            null
        }
    }

    private fun writeEncrypted(file: File, text: String) {
        dir.mkdirs()
        val plain = text.toByteArray(Charsets.UTF_8)
        val blob = try {
            protect(plain)
        } finally {
            plain.fill(0)
        }
        val tmp = File(dir, file.name + ".tmp")
        tmp.writeBytes(blob)
        try {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: Exception) {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
            )
        }
    }

    private fun deleteQuietly(file: File) {
        runCatching { Files.deleteIfExists(file.toPath()) }
        runCatching { Files.deleteIfExists(File(dir, file.name + ".tmp").toPath()) }
    }

    /** Logout clear: a file that survives deletion is an error, not silence. */
    private fun deleteVerified(file: File) {
        Files.deleteIfExists(file.toPath())
        runCatching { Files.deleteIfExists(File(dir, file.name + ".tmp").toPath()) }
        if (file.exists()) {
            throw IllegalStateException("secure store file could not be deleted")
        }
    }

    companion object {
        fun isWindows(): Boolean =
            System.getProperty("os.name")?.lowercase()?.contains("windows") == true

        fun defaultDir(): File = dirForNamespace("production")

        /**
         * Production keeps the historical %APPDATA%\FlyLink dir;
         * each isolated backend gets its own sibling dir so sessions
         * and node prefs never cross between backends.
         */
        fun dirForNamespace(namespace: String): File {
            val appData = System.getenv("APPDATA")
            val base = if (!appData.isNullOrBlank()) {
                File(appData)
            } else {
                File(System.getProperty("user.home"))
            }
            val leaf = if (namespace == "production") {
                if (!appData.isNullOrBlank()) "FlyLink" else ".flylink"
            } else {
                if (!appData.isNullOrBlank()) {
                    "FlyLink-$namespace"
                } else {
                    ".flylink-$namespace"
                }
            }
            return File(base, leaf)
        }

        /**
         * DPAPI store on Windows; in-memory (honest, non-persistent)
         * elsewhere until macOS Keychain lands. Never plaintext.
         */
        fun create(
            namespace: String = "production",
        ): SecureSessionStore =
            if (isWindows()) {
                DpapiSecureSessionStore(dir = dirForNamespace(namespace))
            } else {
                com.flylink.shared.core.account.MemorySecureSessionStore(
                    "仅本次运行（当前系统安全存储接入中）",
                )
            }
    }
}

// --- DPAPI via JNA (crypt32) -------------------------------------------

@Structure.FieldOrder("cbData", "pbData")
internal class DataBlob() : Structure() {
    @JvmField var cbData: Int = 0
    @JvmField var pbData: Pointer? = null

    constructor(data: ByteArray) : this() {
        cbData = data.size
        pbData = Memory(data.size.toLong().coerceAtLeast(1)).apply {
            write(0, data, 0, data.size)
        }
    }
}

internal interface Crypt32 : Library {
    fun CryptProtectData(
        dataIn: DataBlob,
        description: String?,
        optionalEntropy: DataBlob?,
        reserved: Pointer?,
        promptStruct: Pointer?,
        flags: Int,
        dataOut: DataBlob,
    ): Boolean

    fun CryptUnprotectData(
        dataIn: DataBlob,
        description: Pointer?,
        optionalEntropy: DataBlob?,
        reserved: Pointer?,
        promptStruct: Pointer?,
        flags: Int,
        dataOut: DataBlob,
    ): Boolean
}

internal interface Kernel32 : Library {
    fun LocalFree(memory: Pointer?): Pointer?
}

private const val CRYPTPROTECT_UI_FORBIDDEN = 0x1
private val ENTROPY = "FlyLinkDesktop secure store v1".toByteArray(Charsets.UTF_8)

private val crypt32: Crypt32 by lazy { Native.load("crypt32", Crypt32::class.java) }
private val kernel32: Kernel32 by lazy { Native.load("kernel32", Kernel32::class.java) }

internal fun dpapiProtect(plain: ByteArray): ByteArray =
    dpapiCall(plain, protect = true)

internal fun dpapiUnprotect(blob: ByteArray): ByteArray =
    dpapiCall(blob, protect = false)

private fun dpapiCall(input: ByteArray, protect: Boolean): ByteArray {
    val inBlob = DataBlob(input)
    val entropyBlob = DataBlob(ENTROPY)
    val outBlob = DataBlob()
    val ok = if (protect) {
        crypt32.CryptProtectData(
            inBlob, "FlyLink session", entropyBlob, null, null,
            CRYPTPROTECT_UI_FORBIDDEN, outBlob,
        )
    } else {
        crypt32.CryptUnprotectData(
            inBlob, null, entropyBlob, null, null,
            CRYPTPROTECT_UI_FORBIDDEN, outBlob,
        )
    }
    if (!ok) {
        throw IllegalStateException(
            "DPAPI ${if (protect) "protect" else "unprotect"} failed " +
                "(error ${Native.getLastError()})",
        )
    }
    try {
        val out = outBlob.pbData?.getByteArray(0, outBlob.cbData)
            ?: throw IllegalStateException("DPAPI returned no data")
        return out
    } finally {
        kernel32.LocalFree(outBlob.pbData)
    }
}
