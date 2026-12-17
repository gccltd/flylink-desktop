package poc.shared

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Shared JVM-side test: must run on BOTH desktopTest and
 * testAndroidHostTest via jvmSharedTest inheritance.
 */
class JvmSharedTest {
    @Test
    fun actualComesFromJvmSharedMain() {
        assertEquals("jvm-shared", platformLabel())
        assertEquals("hello-jvm-shared", greeting())
    }

    @Test
    fun sha256KnownVector() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            JvmShared.sha256Hex("abc")
        )
    }

    @Test
    fun okhttpVisibleFromJvmSharedMain() {
        assertEquals("https://example.com/poc", JvmShared.probeRequestUrl())
    }
}
