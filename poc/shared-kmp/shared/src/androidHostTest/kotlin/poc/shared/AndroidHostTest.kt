package poc.shared

import kotlin.test.Test
import kotlin.test.assertTrue

class AndroidHostTest {
    @Test
    fun androidEntryUsesSharedCode() {
        assertTrue(androidEntry().startsWith("hello-jvm-shared:"))
    }
}
