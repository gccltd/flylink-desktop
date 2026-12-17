package poc.cmp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CommonTest {
    @Test
    fun stateToggleLogic() {
        val s0 = PocState()
        assertFalse(s0.connected)
        assertEquals("Disconnected", s0.statusText)
        val s1 = s0.toggle()
        assertTrue(s1.connected)
        assertEquals("Connected", s1.statusText)
        assertEquals(1, s1.taps)
    }

    @Test
    fun platformLabelPresent() {
        assertTrue(platformLabel().isNotBlank(), "platformLabel must be supplied by leaf target")
    }

    @Test
    fun nodeListShared() {
        assertEquals(3, pocNodes.size)
    }
}
