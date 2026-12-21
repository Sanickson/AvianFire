package avianfire

import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertTrue

class ParamHintScrollTest {
    private fun edt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

    /** Подсказка стоит у строки вызова: пока строка за краем окна, подсказки нет, вернулась строка на вид, вернулась и подсказка (на новом месте). */
    @Test fun hintFollowsItsLineWhenTheTextScrolls() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("ParamHintScrollTest skipped: headless")
        SettingsStore.load()
        val frame = javax.swing.JFrame()
        lateinit var editor: CodeEditor
        lateinit var scroll: org.fife.ui.rtextarea.RTextScrollPane
        val text = "\n".repeat(60) + "insert into t (a, b) values (1, 2)"
        edt {
            editor = CodeEditor(6, 60)
            scroll = org.fife.ui.rtextarea.RTextScrollPane(editor)
            frame.contentPane.add(scroll)
            frame.pack(); frame.isVisible = true
            editor.text = text
            editor.paramHint!!.requireFocus = false
        }
        try {
            val hint = editor.paramHint!!
            val call = text.indexOf("1, 2") + 3
            edt { editor.caretPosition = call }
            edt { }; edt { }
            assertTrue(hint.visible, "курсор в скобках, строка на виду")
            // текст прокручен наверх: строка вызова за краем окна, подсказка убрана
            edt { scroll.viewport.viewPosition = java.awt.Point(0, 0) }
            edt { }
            assertTrue(!hint.visible, "строка вызова за краем окна")
            // строка снова на виду: подсказка возвращается
            edt { editor.scrollRectToVisible(editor.modelToView2D(call).bounds) }
            edt { }; edt { }
            assertTrue(hint.visible, "строка вернулась на вид")
        } finally {
            edt { editor.paramHint?.hide(); frame.dispose() }
        }
    }
}
