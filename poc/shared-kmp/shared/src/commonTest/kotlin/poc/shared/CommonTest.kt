package poc.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CommonTest {
    @Test
    fun greetingUsesPlatformLabel() {
        assertTrue(greeting().startsWith("hello-"))
        assertTrue(platformLabel().isNotBlank())
    }

    @Test
    fun addWorks() {
        assertEquals(5, add(2, 3))
    }
}
