package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import java.awt.event.ActionEvent
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.text.DefaultEditorKit
import kotlin.test.Test
import kotlin.test.assertEquals

class CrlfNavigationTest {
    @Test
    fun caretNeverStopsBetweenCarriageReturnAndLineFeed() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("CrlfNavigationTest skipped: headless")
        val text = "do\r\nbegin\r\n  x = 1;\r\nend\r\n"
        lateinit var area: RSyntaxTextArea
        fun press(action: String) = SwingUtilities.invokeAndWait { area.actionMap.get(action).actionPerformed(ActionEvent(area, 0, "")) }
        fun caret(): Int { var c = 0; SwingUtilities.invokeAndWait { c = area.caretPosition }; return c }
        SwingUtilities.invokeAndWait {
            area = RSyntaxTextArea(10, 40)
            EditorEnhancements.install(area, { null }, { _, _ -> })
            area.text = text
            JFrame().apply { add(area); pack(); isVisible = true }
        }
        val beginEnd = text.indexOf("begin") + 5      // видимый конец строки: перед `\r`
        // щелчок правее текста даёт позицию между `\r` и `\n`: курсор встаёт перед `\r`
        SwingUtilities.invokeAndWait { area.caretPosition = beginEnd + 1 }
        assertEquals(beginEnd, caret())
        // «Вправо» с конца строки уходит в начало следующей, «Влево» возвращает в конец за одно нажатие
        press(DefaultEditorKit.forwardAction)
        assertEquals(beginEnd + 2, caret())
        press(DefaultEditorKit.backwardAction)
        assertEquals(beginEnd, caret())
        // «Влево» на конце слова сразу сдвигает курсор внутрь слова
        press(DefaultEditorKit.backwardAction)
        assertEquals(beginEnd - 1, caret())
        // «Вниз» не оставляет курсор в щели
        SwingUtilities.invokeAndWait { area.caretPosition = text.indexOf("do") + 2 }
        press(DefaultEditorKit.downAction)
        val c = caret()
        assert(text.substring(c - 1, c + 1) != "\r\n") { "caret in gap at $c" }
        SwingUtilities.invokeAndWait { area.parent?.let { (SwingUtilities.getWindowAncestor(area)).dispose() } }
    }
}
