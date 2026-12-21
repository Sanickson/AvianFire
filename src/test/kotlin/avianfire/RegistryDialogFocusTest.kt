package avianfire

import javax.swing.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RegistryDialogFocusTest {
    private fun db(name: String, ago: Long) = DbEntry(name, path = "/data/$name.GDB").also { it.lastConnected = if (ago > 0) 1_760_000_000_000 - ago * 3_600_000 else 0 }

    private fun open(entries: List<DbEntry>): Triple<Boolean, String?, Boolean> {
        RegistryStore.save(Registry(mutableListOf(FolderEntry("Local", entries.toMutableList()))))
        lateinit var w: MainWindow
        SwingUtilities.invokeAndWait { w = MainWindow() }
        val explorer = MainWindow::class.java.getDeclaredField("explorer").also { it.isAccessible = true }.get(w) as DbExplorer
        SwingUtilities.invokeLater { explorer.showDatabases() }
        val popup = DbExplorer::class.java.getDeclaredField("recentPopup").also { it.isAccessible = true }.get(explorer) as JPanel
        val tree = DbExplorer::class.java.getDeclaredField("registryTree").also { it.isAccessible = true }.get(explorer) as JTree
        // окно показано, обработчик открытия отработал: выделение в дереве ставится в нём (системный фокус зависит от активного окна, его не проверяем)
        val end = System.currentTimeMillis() + 8_000
        while (System.currentTimeMillis() < end && java.awt.Window.getWindows().none { it is JDialog && it.isVisible }) Thread.sleep(100)
        Thread.sleep(800)
        var result: Triple<Boolean, String?, Boolean>? = null
        SwingUtilities.invokeAndWait {
            val node = tree.lastSelectedPathComponent as? javax.swing.tree.DefaultMutableTreeNode
            result = Triple(node != null && node.userObject is DbEntry, (node?.userObject as? DbEntry)?.name, popup.isVisible)
        }
        SwingUtilities.invokeAndWait { java.awt.Window.getWindows().filterIsInstance<JDialog>().filter { it.isVisible }.forEach { it.dispose() }; w.dispose() }
        return result!!
    }

    @Test
    fun initialFocus() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return
        SettingsStore.load(); I18n.init("ru")
        com.formdev.flatlaf.FlatLightLaf.setup(); EditorFont.install()
        // есть недавние: фокус в дереве на самой свежей базе, список под полем поиска не показан
        val (hasSelection, selected, popup) = open(listOf(db("Old", 40), db("Fresh", 1), db("Mid", 10)))
        assertTrue(hasSelection); assertEquals("Fresh", selected); assertFalse(popup)
        // недавних нет: в дереве ничего не выбрано (фокус в поле поиска), списка нет
        val (selected2, _, popup2) = open(listOf(db("A", 0), db("B", 0)))
        assertFalse(selected2); assertFalse(popup2)
    }
}
