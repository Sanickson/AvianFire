package avianfire.debug

import avianfire.*
import javax.swing.*
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Закрыта последняя открытая база: показывается окно «Базы данных», рабочее окно остаётся видимым (полноэкранный режим macOS). */
class LastDatabaseClosedScratchTest {
    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < end) { var ok = false; SwingUtilities.invokeAndWait { ok = check() }; if (ok) return; Thread.sleep(80) }
        throw AssertionError("timeout $what")
    }

    @Test
    fun closingLastDatabaseShowsDatabasesWindow() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return
        if (java.awt.GraphicsEnvironment.isHeadless()) return
        SettingsStore.load(); I18n.init("ru"); com.formdev.flatlaf.FlatLightLaf.setup(); EditorFont.install()
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        RegistryStore.save(Registry(mutableListOf(DbEntry("scratch", path = path, charset = "WIN1251", savedPassword = "masterkey"))))
        WorkspaceStore.default.put("localhost:3050/$path", WorkspaceDb())
        lateinit var w: MainWindow
        SwingUtilities.invokeAndWait { w = MainWindow() }
        var eOrNull: DbEntry? = null
        SwingUtilities.invokeAndWait { eOrNull = w.entryForTest("scratch"); w.connectForTest(eOrNull!!) }
        val e = eOrNull!!
        waitFor("ready") { w.isReadyForTest(e) }
        SwingUtilities.invokeAndWait { w.isVisible = true }
        val explorer = MainWindow::class.java.getDeclaredField("explorer").also { it.isAccessible = true }.get(w) as DbExplorer
        SwingUtilities.invokeLater { explorer.disconnectEntry(e) }
        // последняя база закрыта: окно баз показано, рабочее окно осталось на месте (в полноэкранном режиме macOS его нельзя скрывать)
        waitFor("databases window") { java.awt.Window.getWindows().any { it is JDialog && it.isVisible } }
        SwingUtilities.invokeAndWait { assertTrue(w.isVisible) }
        // открываем базу из окна: окно баз закрывается, рабочее окно по-прежнему на месте
        val open = DbExplorer::class.java.getDeclaredMethod("openFromRegistry", DbEntry::class.java).also { it.isAccessible = true }
        SwingUtilities.invokeLater { open.invoke(explorer, e) }
        waitFor("databases window closed") { java.awt.Window.getWindows().none { it is JDialog && it.isVisible } }
        SwingUtilities.invokeAndWait { assertTrue(w.isVisible) }
        SwingUtilities.invokeAndWait { w.closeConnectionsForTest(); w.dispose() }
    }
}
