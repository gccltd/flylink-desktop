package poc.shared

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import okhttp3.Request

/**
 * Lives in jvmSharedMain: uses java.* APIs and a JVM-only dependency
 * (OkHttp) that commonMain cannot see. Both androidMain and desktopMain
 * must compile against this file unchanged.
 */
actual fun platformLabel(): String = "jvm-shared"

object JvmShared {
    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    fun probeRequestUrl(): String =
        Request.Builder().url("https://example.com/poc").build().url.toString()
}
