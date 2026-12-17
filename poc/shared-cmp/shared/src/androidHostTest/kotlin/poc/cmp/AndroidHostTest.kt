package poc.cmp

import kotlin.test.Test
import kotlin.test.assertTrue

class AndroidHostTest {
    @Test
    fun androidPlatformLabel() {
        // Host test: Build.VERSION.SDK_INT is 0 on the host JVM; only the
        // label shape is asserted. Real device rendering is out of scope.
        assertTrue(platformLabel().startsWith("Android"))
    }
}
