package avianfire

import java.awt.GraphicsEnvironment
import java.awt.event.ActionEvent
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

class TableCreateFormKeysTest {
    private fun onEdt(block: () -> Unit) {
        var error: Throwable? = null
        SwingUtilities.invokeAndWait { try { block() } catch (e: Throwable) { error = e } }
        error?.let { throw it }
    }

    @Test
    fun arrowDownAddsRowAndArrowUpRemovesUntouchedOne() {
        if (GraphicsEnvironment.isHeadless()) return
        onEdt {
            val form = TableCreateForm(FieldDialogData(emptyList(), listOf("UTF8"), emptyMap()))
            val table = TableCreateForm::class.java.getDeclaredField("table").apply { isAccessible = true }.get(form) as ZebraTable
            fun press(action: String) = table.actionMap.get(action).actionPerformed(ActionEvent(table, 0, action))
            table.changeSelection(0, 2, false, false)

            press("selectNextRow")
            assertEquals(2, table.rowCount)
            assertEquals(1, table.selectedRow)
            assertEquals("NEW_FIELD", table.getValueAt(1, 2))

            press("selectPreviousRow")
            assertEquals(1, table.rowCount)
            assertEquals(0, table.selectedRow)

            press("selectNextRow")
            table.setValueAt("PRICE", 1, 2)
            press("selectPreviousRow")
            assertEquals(2, table.rowCount)
            assertEquals(0, table.selectedRow)

            // На последней строке вниз добавляет следующую с неповторяющимся именем.
            table.changeSelection(1, 2, false, false)
            press("selectNextRow")
            assertEquals(3, table.rowCount)
            assertEquals("NEW_FIELD", table.getValueAt(2, 2))
        }
    }
}

class TableCreateFormNameEditorTest {
    @Test
    fun placeholderNameIsSelectedWhenEditingStarts() {
        if (GraphicsEnvironment.isHeadless()) return
        SwingUtilities.invokeAndWait {
            val form = TableCreateForm(FieldDialogData(emptyList(), listOf("UTF8"), emptyMap()))
            val table = TableCreateForm::class.java.getDeclaredField("table").apply { isAccessible = true }.get(form) as ZebraTable
            fun editedField(name: String): javax.swing.JTextField {
                table.setValueAt(name, 0, 2)
                table.editCellAt(0, 2)
                val field = table.editorComponent as javax.swing.JTextField
                table.cellEditor.cancelCellEditing()
                return field
            }
            editedField("NEW_FIELD2").let { assertEquals("NEW_FIELD2", it.selectedText) }
            editedField("PRICE").let { assertEquals(null, it.selectedText) }
        }
    }
}
