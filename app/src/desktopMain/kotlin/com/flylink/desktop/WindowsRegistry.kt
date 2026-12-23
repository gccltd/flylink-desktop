package com.flylink.desktop

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference

/**
 * Registry access via Advapi32, no reg.exe child process.
 * Yi 2026-12-23: every ProcessBuilder("reg", ...) from the
 * console-less GUI flashed a terminal window — theme polling
 * every 30s meant a flash every 30s forever.
 */
private interface Advapi32 : Library {
    fun RegGetValueW(
        hkey: Pointer, subKey: WString, value: WString,
        flags: Int, type: IntByReference?, data: Pointer?,
        size: IntByReference,
    ): Int

    fun RegCreateKeyExW(
        hkey: Pointer, subKey: WString, reserved: Int,
        klass: WString?, options: Int, access: Int,
        security: Pointer?, result: PointerByReference,
        disposition: IntByReference?,
    ): Int

    fun RegSetValueExW(
        hkey: Pointer, value: WString, reserved: Int,
        type: Int, data: Pointer, size: Int,
    ): Int

    fun RegDeleteValueW(hkey: Pointer, value: WString): Int
    fun RegCloseKey(hkey: Pointer): Int
}

private val advapi: Advapi32? by lazy {
    try {
        Native.load("advapi32", Advapi32::class.java)
    } catch (e: Throwable) {
        null
    }
}

private val HKEY_CURRENT_USER = Pointer(0x80000001L)
private const val RRF_RT_REG_SZ = 0x00000002
private const val RRF_RT_REG_DWORD = 0x00000010
private const val REG_SZ = 1
private const val KEY_SET_VALUE = 0x0002

/** Strip the HKCU\ prefix reg.exe accepted; Advapi32 wants the subkey. */
private fun subKeyOf(key: String): String =
    key.removePrefix("HKCU\\").removePrefix("HKEY_CURRENT_USER\\")

/** Read a REG_SZ or REG_DWORD value as text; null when absent. */
internal fun readWindowsRegistryValue(key: String, valueName: String): String? {
    val lib = advapi ?: return null
    val sub = WString(subKeyOf(key))
    val name = WString(valueName)
    // DWORD first (theme/accessibility flags), then SZ.
    val dwordSize = IntByReference(4)
    val dwordBuf = Memory(4)
    if (lib.RegGetValueW(
            HKEY_CURRENT_USER, sub, name, RRF_RT_REG_DWORD,
            null, dwordBuf, dwordSize,
        ) == 0
    ) {
        return dwordBuf.getInt(0).toString()
    }
    val size = IntByReference(0)
    if (lib.RegGetValueW(
            HKEY_CURRENT_USER, sub, name, RRF_RT_REG_SZ,
            null, null, size,
        ) != 0 || size.value <= 0
    ) {
        return null
    }
    val buf = Memory(size.value.toLong())
    if (lib.RegGetValueW(
            HKEY_CURRENT_USER, sub, name, RRF_RT_REG_SZ,
            null, buf, size,
        ) != 0
    ) {
        return null
    }
    return buf.getWideString(0)
}

internal fun writeWindowsRegistryString(
    key: String,
    valueName: String,
    data: String,
): Boolean {
    val lib = advapi ?: return false
    val result = PointerByReference()
    if (lib.RegCreateKeyExW(
            HKEY_CURRENT_USER, WString(subKeyOf(key)), 0, null,
            0, KEY_SET_VALUE, null, result, null,
        ) != 0
    ) {
        return false
    }
    val hkey = result.value
    try {
        val bytes = (data + "\u0000").toByteArray(Charsets.UTF_16LE)
        val buf = Memory(bytes.size.toLong()).apply {
            write(0, bytes, 0, bytes.size)
        }
        return lib.RegSetValueExW(
            hkey, WString(valueName), 0, REG_SZ, buf, bytes.size,
        ) == 0
    } finally {
        lib.RegCloseKey(hkey)
    }
}

internal fun deleteWindowsRegistryValue(key: String, valueName: String): Boolean {
    val lib = advapi ?: return false
    val result = PointerByReference()
    if (lib.RegCreateKeyExW(
            HKEY_CURRENT_USER, WString(subKeyOf(key)), 0, null,
            0, KEY_SET_VALUE, null, result, null,
        ) != 0
    ) {
        return false
    }
    val hkey = result.value
    try {
        return lib.RegDeleteValueW(hkey, WString(valueName)) == 0
    } finally {
        lib.RegCloseKey(hkey)
    }
}
