package com.flylink.desktop.grant

import com.flylink.desktop.NamedPipeTransport
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Real Windows CNG device key: create (TPM first, software fallback),
 * export the public half, sign, verify with the JDK, delete.
 * Runs on the Windows CI runner; everywhere else it skips and a skip
 * is not evidence. lucky real-machine verification is still owed.
 */
class CngDeviceKeyTest {

    @Test
    fun cngKeyCreatesSignsAndVerifies() {
        assumeTrue("CNG device key requires Windows", NamedPipeTransport.isWindows())
        val store = CngDeviceKeyStore(
            "FlyLink-DeviceKey-CI-${ProcessHandle.current().pid()}",
        )
        try {
            val publicKey = store.ensureKey()
            assertEquals(32, base64UrlDecode(publicKey.x).size)
            assertEquals(32, base64UrlDecode(publicKey.y).size)

            // Same key on second ensure (persisted, not recreated).
            assertEquals(publicKey.fingerprint, store.ensureKey().fingerprint)

            val data = "flylink-cng-test".toByteArray()
            val raw = store.signEs256(data)
            assertEquals(64, raw.size)

            val params = AlgorithmParameters.getInstance("EC").apply {
                init(ECGenParameterSpec("secp256r1"))
            }.getParameterSpec(ECParameterSpec::class.java)
            val jdkPublic = KeyFactory.getInstance("EC").generatePublic(
                ECPublicKeySpec(
                    ECPoint(
                        BigInteger(1, base64UrlDecode(publicKey.x)),
                        BigInteger(1, base64UrlDecode(publicKey.y)),
                    ),
                    params,
                ),
            )
            val verified = Signature.getInstance("SHA256withECDSA").apply {
                initVerify(jdkPublic)
                update(data)
            }.verify(rawToDerForTest(raw))
            assertTrue(verified, "CNG ES256 signature must verify with JDK")
        } finally {
            runCatching { store.deleteKey() }
        }
    }

    private fun rawToDerForTest(raw: ByteArray): ByteArray {
        fun encodeInt(bytes: ByteArray): ByteArray {
            var value = bytes.dropWhile { it == 0.toByte() }.toByteArray()
            if (value.isEmpty()) value = byteArrayOf(0)
            if (value[0].toInt() and 0x80 != 0) value = byteArrayOf(0) + value
            return byteArrayOf(0x02, value.size.toByte()) + value
        }
        val body = encodeInt(raw.copyOfRange(0, 32)) +
            encodeInt(raw.copyOfRange(32, 64))
        return byteArrayOf(0x30, body.size.toByte()) + body
    }
}
