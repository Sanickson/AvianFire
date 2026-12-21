package avianfire

import java.awt.event.KeyEvent
import kotlin.test.Test
import kotlin.test.assertContentEquals

class HexEditorTest {
    private val editor = HexEditor(byteArrayOf(0x10, 0x20, 0x30))

    // события отдаются слушателям напрямую: dispatchEvent отправил бы их владельцу фокуса
    private fun press(code: Int) = editor.keyListeners.forEach { it.keyPressed(KeyEvent(editor, KeyEvent.KEY_PRESSED, 0, 0, code, KeyEvent.CHAR_UNDEFINED)) }
    private fun type(c: Char) = editor.keyListeners.forEach { it.keyTyped(KeyEvent(editor, KeyEvent.KEY_TYPED, 0, 0, KeyEvent.VK_UNDEFINED, c)) }

    @Test
    fun overwritesNibblesAndAdvances() {
        type('a'); type('B')
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0x20, 0x30), editor.bytes())
        type('f')
        assertContentEquals(byteArrayOf(0xAB.toByte(), 0xF0.toByte(), 0x30), editor.bytes())
    }

    @Test
    fun appendsAtEndAndDeletes() {
        press(KeyEvent.VK_RIGHT); press(KeyEvent.VK_RIGHT); press(KeyEvent.VK_RIGHT)
        type('1'); type('2')
        assertContentEquals(byteArrayOf(0x10, 0x20, 0x30, 0x12), editor.bytes())
        press(KeyEvent.VK_BACK_SPACE)
        assertContentEquals(byteArrayOf(0x10, 0x20, 0x30), editor.bytes())
        press(KeyEvent.VK_HOME); press(KeyEvent.VK_DELETE)
        assertContentEquals(byteArrayOf(0x20, 0x30), editor.bytes())
    }

    @Test
    fun insertModeAndTextPane() {
        press(KeyEvent.VK_INSERT)
        type('f'); type('f')
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0x10, 0x20, 0x30), editor.bytes())
        press(KeyEvent.VK_TAB)
        type('A')
        assertContentEquals(byteArrayOf(0xFF.toByte(), 0x41, 0x10, 0x20, 0x30), editor.bytes())
    }
}
