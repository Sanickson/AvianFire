package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import kotlin.test.Test
import kotlin.test.assertEquals

class TabSettingsTest {
    private fun editor(spaces: Boolean, text: String): RSyntaxTextArea = RSyntaxTextArea().apply {
        tabSize = 4; tabsEmulated = spaces; this.text = text
    }

    private fun press(e: RSyntaxTextArea, action: String) =
        e.actionMap.get(action).actionPerformed(java.awt.event.ActionEvent(e, 0, action))

    @Test fun tabInsertsSpacesWhenEmulated() {
        val e = editor(true, "ab"); e.caretPosition = 1
        press(e, javax.swing.text.DefaultEditorKit.insertTabAction)
        assertEquals("a   b", e.text)
    }

    @Test fun tabInsertsTabCharacterOtherwise() {
        val e = editor(false, "ab"); e.caretPosition = 1
        press(e, javax.swing.text.DefaultEditorKit.insertTabAction)
        assertEquals("a\tb", e.text)
    }

    @Test fun blockIndentUsesSpacesToo() {
        val e = editor(true, "a\nb"); e.selectAll()
        press(e, javax.swing.text.DefaultEditorKit.insertTabAction)
        assertEquals("    a\n    b", e.text)
    }
}
