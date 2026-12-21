package com.flylink.desktop.grant

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import java.security.MessageDigest

/**
 * Windows CNG device key: P-256, private key non-exportable.
 *
 * Provider order follows decision D6: the Microsoft Platform Crypto
 * Provider (TPM-backed) first; if the machine has no usable TPM the
 * Microsoft Software Key Storage Provider is used and the key is
 * registered with grade [KeyGrade.SOFTWARE] so the backend knows.
 *
 * The key is persisted under [keyName] in the current user's key
 * store. Export policy is set to 0 (no export) before finalising, so
 * the private key cannot be extracted even by this process; signing
 * happens inside CNG via NCryptSignHash over a SHA-256 digest, which
 * returns the raw JOSE r||s ES256 signature.
 *
 * This class only runs on Windows; constructing it elsewhere is a
 * programming error (Main wires it only on Windows). The Windows CI
 * runner exercises create/sign/verify/delete with a throwaway key
 * name; lucky real-machine verification is still outstanding.
 */
class CngDeviceKeyStore(
    private val keyName: String = DEFAULT_KEY_NAME,
) : DeviceKeyStore {

    override fun ensureKey(): DevicePublicKey = withKey { key, grade ->
        exportPublicKey(key, grade)
    }

    override fun signEs256(data: ByteArray): ByteArray = withKey { key, _ ->
        val digest = MessageDigest.getInstance("SHA-256").digest(data)
        val needed = IntByReference()
        checkStatus(
            ncrypt.NCryptSignHash(
                key, null, digest, digest.size, null, 0, needed, 0,
            ),
            "NCryptSignHash(size)",
        )
        val signature = ByteArray(needed.value)
        val written = IntByReference()
        checkStatus(
            ncrypt.NCryptSignHash(
                key, null, digest, digest.size,
                signature, signature.size, written, 0,
            ),
            "NCryptSignHash",
        )
        val raw = signature.copyOf(written.value)
        require(raw.size == 64) { "ES256 signature must be 64 bytes, got ${raw.size}" }
        raw
    }

    /** Deletes the persisted key. Used by tests; not a user action. */
    fun deleteKey() {
        for ((providerName, _) in PROVIDERS) {
            val provider = openProvider(providerName) ?: continue
            try {
                val keyRef = PointerByReference()
                val status = ncrypt.NCryptOpenKey(
                    provider, keyRef, WString(keyName), 0, 0,
                )
                if (status == ERROR_SUCCESS) {
                    // NCryptDeleteKey frees the handle itself.
                    ncrypt.NCryptDeleteKey(keyRef.value, 0)
                    return
                }
            } finally {
                ncrypt.NCryptFreeObject(provider)
            }
        }
    }

    private fun <T> withKey(block: (Pointer, KeyGrade) -> T): T {
        // Existing key first (either provider), then create TPM-first.
        for ((providerName, grade) in PROVIDERS) {
            val provider = openProvider(providerName) ?: continue
            try {
                val key = openExistingKey(provider)
                if (key != null) {
                    try {
                        return block(key, grade)
                    } finally {
                        ncrypt.NCryptFreeObject(key)
                    }
                }
            } finally {
                ncrypt.NCryptFreeObject(provider)
            }
        }
        var lastError: Exception? = null
        for ((providerName, grade) in PROVIDERS) {
            val provider = openProvider(providerName) ?: continue
            try {
                val key = createKey(provider)
                try {
                    return block(key, grade)
                } finally {
                    ncrypt.NCryptFreeObject(key)
                }
            } catch (e: Exception) {
                lastError = e
            } finally {
                ncrypt.NCryptFreeObject(provider)
            }
        }
        throw IllegalStateException(
            "无法创建设备密钥（TPM 与软件钥都失败）: ${lastError?.message}",
            lastError,
        )
    }

    private fun openProvider(name: String): Pointer? {
        val ref = PointerByReference()
        val status = ncrypt.NCryptOpenStorageProvider(ref, WString(name), 0)
        return if (status == ERROR_SUCCESS) ref.value else null
    }

    private fun openExistingKey(provider: Pointer): Pointer? {
        val ref = PointerByReference()
        val status = ncrypt.NCryptOpenKey(provider, ref, WString(keyName), 0, 0)
        return if (status == ERROR_SUCCESS) ref.value else null
    }

    private fun createKey(provider: Pointer): Pointer {
        val ref = PointerByReference()
        checkStatus(
            ncrypt.NCryptCreatePersistedKey(
                provider, ref, WString(ALG_ECDSA_P256), WString(keyName), 0, 0,
            ),
            "NCryptCreatePersistedKey",
        )
        val key = ref.value
        try {
            // Non-exportable: export policy 0 = no plaintext export,
            // no archiving. Set before finalize so it is baked in.
            val policy = Memory(4).apply { setInt(0, 0) }
            checkStatus(
                ncrypt.NCryptSetProperty(
                    key, WString(PROPERTY_EXPORT_POLICY), policy, 4, 0,
                ),
                "NCryptSetProperty(Export Policy)",
            )
            checkStatus(ncrypt.NCryptFinalizeKey(key, 0), "NCryptFinalizeKey")
        } catch (e: Exception) {
            runCatching { ncrypt.NCryptDeleteKey(key, 0) }
            throw e
        }
        return key
    }

    private fun exportPublicKey(key: Pointer, grade: KeyGrade): DevicePublicKey {
        val needed = IntByReference()
        checkStatus(
            ncrypt.NCryptExportKey(
                key, null, WString(BLOB_ECC_PUBLIC), null, null, 0, needed, 0,
            ),
            "NCryptExportKey(size)",
        )
        val blob = ByteArray(needed.value)
        val written = IntByReference()
        checkStatus(
            ncrypt.NCryptExportKey(
                key, null, WString(BLOB_ECC_PUBLIC), null,
                blob, blob.size, written, 0,
            ),
            "NCryptExportKey",
        )
        // BCRYPT_ECCKEY_BLOB: dwMagic(4) + cbKey(4) + X(cbKey) + Y(cbKey).
        require(written.value >= 8) { "ECC public blob too small" }
        val cbKey = (blob[4].toInt() and 0xff) or
            ((blob[5].toInt() and 0xff) shl 8) or
            ((blob[6].toInt() and 0xff) shl 16) or
            ((blob[7].toInt() and 0xff) shl 24)
        require(cbKey == 32 && written.value >= 8 + 64) {
            "expected P-256 public blob, cbKey=$cbKey size=${written.value}"
        }
        val x = blob.copyOfRange(8, 40)
        val y = blob.copyOfRange(40, 72)
        return DevicePublicKey(base64Url(x), base64Url(y), grade, keyName)
    }

    private fun checkStatus(status: Int, what: String) {
        if (status != ERROR_SUCCESS) {
            throw IllegalStateException(
                "$what failed: 0x${status.toUInt().toString(16)}",
            )
        }
    }

    companion object {
        const val DEFAULT_KEY_NAME = "FlyLink-DeviceKey-v1"
        private const val ERROR_SUCCESS = 0
        private const val ALG_ECDSA_P256 = "ECDSA_P256"
        private const val BLOB_ECC_PUBLIC = "ECCPUBLICBLOB"
        private const val PROPERTY_EXPORT_POLICY = "Export Policy"
        private val PROVIDERS = listOf(
            "Microsoft Platform Crypto Provider" to KeyGrade.TPM,
            "Microsoft Software Key Storage Provider" to KeyGrade.SOFTWARE,
        )
    }
}

// --- CNG key storage (ncrypt.dll) via JNA ------------------------------

internal interface NCrypt : Library {
    fun NCryptOpenStorageProvider(
        provider: PointerByReference,
        providerName: WString,
        flags: Int,
    ): Int

    fun NCryptOpenKey(
        provider: Pointer,
        key: PointerByReference,
        keyName: WString,
        legacyKeySpec: Int,
        flags: Int,
    ): Int

    fun NCryptCreatePersistedKey(
        provider: Pointer,
        key: PointerByReference,
        algorithmId: WString,
        keyName: WString,
        legacyKeySpec: Int,
        flags: Int,
    ): Int

    fun NCryptSetProperty(
        key: Pointer,
        property: WString,
        input: Pointer,
        inputSize: Int,
        flags: Int,
    ): Int

    fun NCryptFinalizeKey(key: Pointer, flags: Int): Int

    fun NCryptExportKey(
        key: Pointer,
        exportKey: Pointer?,
        blobType: WString,
        parameterList: Pointer?,
        output: ByteArray?,
        outputSize: Int,
        resultSize: IntByReference,
        flags: Int,
    ): Int

    fun NCryptSignHash(
        key: Pointer,
        paddingInfo: Pointer?,
        hashValue: ByteArray,
        hashSize: Int,
        signature: ByteArray?,
        signatureSize: Int,
        resultSize: IntByReference,
        flags: Int,
    ): Int

    fun NCryptDeleteKey(key: Pointer, flags: Int): Int

    fun NCryptFreeObject(handle: Pointer): Int
}

private val ncrypt: NCrypt by lazy {
    // CNG names are LPCWSTR; the interface uses JNA WString so the
    // UTF-16 mapping is explicit, not charset-dependent.
    Native.load("ncrypt", NCrypt::class.java)
}
