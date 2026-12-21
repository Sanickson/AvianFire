package avianfire

import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JFrame
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class CodeEditorTest {
    private val tab = KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0)

    private fun onEdt(block: () -> Unit) {
        var error: Throwable? = null
        SwingUtilities.invokeAndWait { try { block() } catch (e: Throwable) { error = e } }
        error?.let { throw it }
    }

    private fun pressTab(editor: CodeEditor) =
        editor.actionMap.get(editor.inputMap.get(tab)).actionPerformed(ActionEvent(editor, 0, ""))

    @Test
    fun expandsTemplatesOnlyWhenEditable() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("CodeEditorTest skipped: headless")
        SettingsStore.load()
        onEdt {
            val editable = CodeEditor(5, 40)
            editable.text = "dcl"
            editable.caretPosition = 3
            pressTab(editable)
            assertEquals("declare variable ;", editable.text)

            val readOnly = CodeEditor(5, 40, editable = false)
            assertNotEquals("avianfire.expandTemplate", readOnly.inputMap.get(tab))
            // без базы автодополнения нет, но вызов безопасен
            assertNull(editable.complete())
        }
    }

    @Test
    fun subscriptionsFollowTheWindow() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("CodeEditorTest skipped: headless")
        SettingsStore.load()
        onEdt {
            val editor = CodeEditor(5, 40)
            val frame = JFrame().apply { add(editor); pack(); isVisible = true }
            assertEquals("avianfire.expandTemplate", editor.inputMap.get(tab))
            // окно закрыто: подписка на настройки снята, редактор не удерживается
            frame.remove(editor)
            assertNotEquals("avianfire.expandTemplate", editor.inputMap.get(tab))
            // повторный показ возвращает шаблоны
            frame.add(editor); frame.validate()
            assertEquals("avianfire.expandTemplate", editor.inputMap.get(tab))
            frame.dispose()
        }
    }

    @Test
    fun keepsLineBreaksAsLfInsideTheEditorUnlessAskedNot() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("CodeEditorTest skipped: headless")
        SettingsStore.load()
        onEdt {
            val editor = CodeEditor(5, 40)
            // загрузка текста из базы и вставка из буфера: везде `\n`, один шаг отмены на вставку
            editor.text = "begin\r\n  x = 1;\r\nend"
            assertEquals("begin\n  x = 1;\nend", editor.text)
            editor.caretPosition = editor.text.length
            editor.replaceSelection("\r\n-- tail\r\n-- more\rlast")
            assertEquals("begin\n  x = 1;\nend\n-- tail\n-- more\nlast", editor.text)
            // файлы скриптов и отладка: текст как есть
            val raw = CodeEditor(5, 40, normalizeEol = false)
            raw.text = "a\r\nb"
            assertEquals("a\r\nb", raw.text)
        }
    }
}
