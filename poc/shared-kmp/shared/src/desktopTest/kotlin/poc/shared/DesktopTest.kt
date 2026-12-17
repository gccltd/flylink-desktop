package poc.shared

import kotlin.test.Test
import kotlin.test.assertTrue

class DesktopTest {
    @Test
    fun desktopEntryUsesSharedCode() {
        assertTrue(desktopEntry().startsWith("hello-jvm-shared:"))
        assertTrue(desktopHomeName().isNotBlank())
    }
}
