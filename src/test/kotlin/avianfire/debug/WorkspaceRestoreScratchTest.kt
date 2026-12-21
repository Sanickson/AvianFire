package avianfire.debug

import avianfire.DbEntry
import avianfire.MainWindow
import avianfire.Registry
import avianfire.RegistryStore
import avianfire.WorkspaceDb
import avianfire.WorkspaceStore
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

/** Рабочий стол целиком: вкладки сохраняются при отключении базы и открываются при подключении (см. [ScratchDb]). */
class WorkspaceRestoreScratchTest {
    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < end) {
            var ok = false
            SwingUtilities.invokeAndWait { ok = condition() }
            if (ok) return
            Thread.sleep(50)
        }
        throw AssertionError("timeout waiting for $what")
    }

    @Test
    fun tabsComeBackAfterReconnect() {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("WorkspaceRestoreScratchTest skipped: no AVF_SCRATCH_URL")
        if (java.awt.GraphicsEnvironment.isHeadless()) return println("WorkspaceRestoreScratchTest skipped: headless")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        // реестр и рабочий стол лежат в изолированной домашней папке тестов (build/test-home)
        RegistryStore.save(Registry(mutableListOf(DbEntry("scratch", path = path, charset = "WIN1251", savedPassword = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey"))))
        WorkspaceStore.default.put("localhost:3050/$path", WorkspaceDb())

        var window: MainWindow? = null
        SwingUtilities.invokeAndWait { window = MainWindow() }
        val w = window!!
        var entry: DbEntry? = null
        SwingUtilities.invokeAndWait { entry = w.entryForTest("scratch"); w.connectForTest(entry!!) }
        val e = entry!!
        waitFor("connection and empty workspace") { w.isReadyForTest(e) }

        SwingUtilities.invokeAndWait {
            w.openForTest(e, avianfire.Kind.PROCEDURES, "P_CALL")
            w.addSqlForTest(e, "select 1 from rdb\$database", false)
            w.addSqlForTest(e, "-- script\nselect 2 from t;", true)
            w.openDebuggerForTest(e, "P_INNER")
            w.selectTabForTest(e, 1)
        }
        var before: WorkspaceDb? = null
        SwingUtilities.invokeAndWait { w.saveWorkspacesForTest(); before = w.workspaceForTest(e) }
        assertEquals(listOf("object", "sql", "sql", "debug"), before!!.tabs.map { it.type })
        assertEquals(1, before!!.selected)

        // отключение базы закрывает вкладки, но сначала запоминает их; подключение открывает снова
        SwingUtilities.invokeAndWait { w.disconnected(e) }
        var closed: WorkspaceDb? = null
        SwingUtilities.invokeAndWait { closed = w.workspaceForTest(e) }
        assertEquals(null, closed)
        SwingUtilities.invokeAndWait { w.connected(e) }
        waitFor("tabs restored one by one") { w.isReadyForTest(e) }
        var after: WorkspaceDb? = null
        SwingUtilities.invokeAndWait { after = w.workspaceForTest(e) }
        assertEquals(before, after)

        // объекты и отладка восстанавливаются заглушками, настоящими становятся при выборе вкладки
        var lazy = 0
        SwingUtilities.invokeAndWait { lazy = w.lazyTabsForTest(e) }
        assertEquals(2, lazy)
        SwingUtilities.invokeAndWait { w.selectTabForTest(e, 0); w.selectTabForTest(e, 3) }
        waitFor("lazy tabs loaded") { w.lazyTabsForTest(e) == 0 }
        var loaded: WorkspaceDb? = null
        SwingUtilities.invokeAndWait { loaded = w.workspaceForTest(e) }
        assertEquals(listOf("object", "sql", "sql", "debug"), loaded!!.tabs.map { it.type })
        assertEquals(3, loaded!!.selected)

        SwingUtilities.invokeAndWait { w.closeConnectionsForTest(); w.dispose() }
    }
}
