package avianfire

import com.formdev.flatlaf.FlatLightLaf
import javax.swing.UIManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UiFontTest {
    @Test
    fun bundledFontBecomesTheDefaultInterfaceFont() {
        UiFont.install()
        FlatLightLaf.setup()
        val font = UIManager.getFont("Label.font")
        assertEquals(UiFont.BUNDLED, font.family)
        assertEquals(13, font.size)
        assertEquals(UiFont.BUNDLED, UIManager.getFont("Tree.font").family)
        assertTrue(UiFont.create("Нет Такого Шрифта", 13).family == UiFont.BUNDLED)
        assertEquals(UiFont.MAX_SIZE, UiFont.create(UiFont.BUNDLED, 99).size)
    }
}
