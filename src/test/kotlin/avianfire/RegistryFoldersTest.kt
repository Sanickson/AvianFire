package avianfire

import javax.swing.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RegistryFoldersTest {
    private fun flags(items: List<Entry>): List<Boolean> = items.filterIsInstance<FolderEntry>().flatMap { listOf(it.expanded) + flags(it.children) }

    @Test
    fun collapseAndExpandAllArePersisted() {
        if (java.awt.GraphicsEnvironment.isHeadless()) return
        SettingsStore.load(); I18n.init("ru")
        com.formdev.flatlaf.FlatLightLaf.setup(); EditorFont.install()
        RegistryStore.save(Registry(mutableListOf(
            FolderEntry("A", mutableListOf(FolderEntry("B", mutableListOf(DbEntry("x"))), DbEntry("y"))),
            FolderEntry("C", mutableListOf(DbEntry("z")), expanded = false),
        )))
        lateinit var w: MainWindow
        SwingUtilities.invokeAndWait { w = MainWindow() }
        val explorer = MainWindow::class.java.getDeclaredField("explorer").also { it.isAccessible = true }.get(w) as DbExplorer
        val m = DbExplorer::class.java.getDeclaredMethod("setAllFolders", Boolean::class.java).also { it.isAccessible = true }
        // состояние при запуске восстановлено из файла
        assertEquals(listOf(true, true, false), flags(RegistryStore.load().items))
        val tree = DbExplorer::class.java.getDeclaredField("registryTree").also { it.isAccessible = true }.get(explorer) as JTree
        SwingUtilities.invokeAndWait { m.invoke(explorer, false) }
        assertEquals(listOf(false, false, false), flags(RegistryStore.load().items))
        // свёрнуты все папки, в том числе вложенные: видны только две верхние (раньше сворачивание шло от родителей и раскрывало их обратно)
        assertEquals(2, tree.rowCount)
        SwingUtilities.invokeAndWait { m.invoke(explorer, true) }
        assertTrue(flags(RegistryStore.load().items).all { it })
        assertEquals(6, tree.rowCount)
    }
}
