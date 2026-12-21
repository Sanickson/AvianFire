package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HotkeysTest {
    @Test
    fun defaultsAreUnique() {
        val all = HotkeyAction.values().map { Hotkeys.default(it) }
        assertEquals(all.size, all.toSet().size)
    }

    @Test
    fun encodeDecodeRoundTrip() {
        for (a in HotkeyAction.values()) {
            val s = Hotkeys.default(a)
            assertEquals(s, Hotkeys.decode(Hotkeys.encode(s)), a.name)
        }
    }

    @Test
    fun overrideWinsAndConflictsAreFound() {
        val k = Hotkeys.default(HotkeyAction.COMMIT)
        val overrides = mapOf(HotkeyAction.STOP.name to Hotkeys.encode(k))
        assertEquals(k, Hotkeys.stroke(HotkeyAction.STOP, overrides))
        assertEquals(HotkeyAction.COMMIT, Hotkeys.conflict(HotkeyAction.STOP, k, emptyMap()))
        assertNull(Hotkeys.conflict(HotkeyAction.STOP, Hotkeys.default(HotkeyAction.STOP), emptyMap()))
    }

    @Test
    fun displayContainsKey() {
        assertTrue(Hotkeys.display(HotkeyAction.REFRESH).contains("F5"))
        assertNotNull(Hotkeys.decode("mod+shift+75"))
        assertNull(Hotkeys.decode("garbage"))
    }
}
