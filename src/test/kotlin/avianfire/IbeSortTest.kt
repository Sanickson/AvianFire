package avianfire

import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

class IbeSortTest {
    @Test
    fun sortingDoesNotBreakSelection() {
        SwingUtilities.invokeAndWait {
            val d = IbeImportDialog(null, IbeImportDialog.Mode.TEMPLATES, emptyList(), listOf(Template("b", "x")))
            d.show(IbeData(emptyList(), listOf(Template("a", "1"), Template("b", "2"), Template("c", "3", false))))
            fun find(c: java.awt.Container): javax.swing.JTable? = c.components.firstNotNullOfOrNull { (it as? javax.swing.JTable) ?: (it as? java.awt.Container)?.let { n -> find(n) } }
            val t = find(d.contentPane)!!
            t.rowSorter.toggleSortOrder(3) // по примечанию
            t.rowSorter.toggleSortOrder(3) // и обратно: по убыванию
            // модель не переставляется: галочки остаются у своих шаблонов
            assertEquals(listOf(true, false, false), (0 until 3).map { t.model.getValueAt(it, 0) })
            assertEquals(3, t.rowCount)
        }
    }
}
