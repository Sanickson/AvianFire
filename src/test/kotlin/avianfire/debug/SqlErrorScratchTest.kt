package avianfire.debug

import avianfire.DbEntry
import avianfire.ErrorPanel
import avianfire.QueryTab
import avianfire.SqlTab
import javax.swing.JLabel
import javax.swing.JTabbedPane
import javax.swing.SwingUtilities
import javax.swing.table.TableModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ошибка запроса: панель внизу вкладки «Текст» (не модальное окно), полный текст в истории, следующий успешный запуск панель убирает. */
class SqlErrorScratchTest {
    private fun field(target: Any, name: String): Any {
        val f = generateSequence<Class<*>>(target.javaClass) { it.superclass }.firstNotNullOf { c -> c.declaredFields.firstOrNull { it.name == name } }
        f.isAccessible = true
        return f.get(target)
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < end) { if (check()) return; Thread.sleep(100) }
        throw AssertionError("timeout: $what")
    }

    @Test
    fun failedQueryShowsErrorPanelAndHistoryDetails() {
        if (System.getenv("AVF_SCRATCH_URL") == null) return println("SqlErrorScratchTest skipped: no AVF_SCRATCH_URL")
        val db = ScratchDb.db()!!
        try {
            var tab: SqlTab? = null
            SwingUtilities.invokeAndWait { tab = QueryTab(DbEntry("scratch"), { db }, { null }, { _, _ -> }, { }) }
            val t = tab!!
            val panel = field(t, "errorPanel") as ErrorPanel
            val pages = field(t, "pages") as JTabbedPane
            val history = field(t, "historyModel") as TableModel
            SwingUtilities.invokeAndWait { pages.selectedIndex = 1; t.editor.text = "select * from NO_SUCH_TABLE_X"; t.run() }
            waitFor("error panel") { panel.shown.contains("NO_SUCH_TABLE_X") }
            assertEquals(0, pages.selectedIndex) // вернулись на «Текст», где панель ошибки
            waitFor("history record") { history.rowCount == 1 }
            val details = field(t, "historyDetails") as List<*>
            assertTrue((details[0] as String).contains("NO_SUCH_TABLE_X") && (details[0] as String).contains("select * from NO_SUCH_TABLE_X"))
            // успешный запрос убирает панель
            SwingUtilities.invokeAndWait { t.editor.text = "select 1 from rdb\$database"; t.run() }
            waitFor("panel hidden") { panel.shown.isEmpty() }
            waitFor("second history record") { history.rowCount == 2 }
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
    }
}
