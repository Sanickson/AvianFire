package avianfire

import org.fife.ui.rsyntaxtextarea.RSyntaxTextArea
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import javax.swing.JLabel
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

/** Клавиатурные шаблоны работают и в редакторе процедуры (обычный и ленивый режим), а не только в SQL-редакторе. */
class RoutineTemplatesTest {
    private fun editor(tab: Any, name: String): RSyntaxTextArea {
        val f = tab.javaClass.getDeclaredField(name).apply { isAccessible = true }
        return f.get(tab) as RSyntaxTextArea
    }

    @Test
    fun tabExpandsTemplateInRoutineEditors() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("RoutineTemplatesTest skipped: headless")
        SettingsStore.load()
        val host = EditorHost(
            entry = DbEntry("t", path = "/x"), dbProvider = { null }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {},
            openDebugger = { _, _ -> }, openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
        )
        SwingUtilities.invokeAndWait {
            val tab = RoutineEditorTab(host, Kind.PROCEDURES, null)
            for (name in listOf("normalEditor", "bodyEditor")) {
                val area = editor(tab, name)
                area.text = "begin\n    dcl"
                area.caretPosition = area.text.length
                val action = area.actionMap.get(area.inputMap.get(KeyStroke.getKeyStroke(KeyEvent.VK_TAB, 0)))
                action.actionPerformed(ActionEvent(area, 0, ""))
                assertEquals("begin\n    declare variable ;", area.text, name)
            }
            tab.dispose()
        }
    }
}
