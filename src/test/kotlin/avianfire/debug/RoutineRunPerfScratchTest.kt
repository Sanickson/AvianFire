package avianfire.debug

import avianfire.ConnectionProfile
import avianfire.Db
import avianfire.DbEntry
import avianfire.EditorHost
import avianfire.Kind
import avianfire.PerfResult
import avianfire.RoutineEditorTab
import javax.swing.JLabel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Запуск процедуры из редактора замеряет счётчики таблиц и время через MON$ (вкладка «Анализ производительности»). */
class RoutineRunPerfScratchTest {
    @Test
    fun procedureRunShowsPerformanceAnalysis() = runAndCheck(Kind.PROCEDURES, "P_CUR")

    @Test
    fun functionRunShowsPerformanceAnalysis() = runAndCheck(Kind.INTERNAL_FUNCTIONS, "F_CNT")

    private fun runAndCheck(kind: Kind, name: String) {
        val url = System.getenv("AVF_SCRATCH_URL") ?: return println("RoutineRunPerfScratchTest skipped: no AVF_SCRATCH_URL")
        ScratchDb.connect()?.close()
        val path = Regex("//[^/]*/(/.*?)(\\?|$)").find(url)!!.groupValues[1]
        val entry = DbEntry("scratch", path = path, charset = "WIN1251")
        val db = Db(ConnectionProfile(path = path, user = System.getenv("AVF_SCRATCH_USER") ?: "SYSDBA", password = System.getenv("AVF_SCRATCH_PASSWORD") ?: "masterkey", charset = "WIN1251"))
        try {
            val host = EditorHost(
                entry = entry, dbProvider = { db }, objectsProvider = { null }, hint = {}, openObject = { _, _ -> }, openSql = {}, openDebugger = { _, _ -> },
                openScript = {}, newObject = { _, _ -> }, objectsChanged = {}, dropObject = { _, _ -> }, ddlExecuted = {},
            )
            var tab: RoutineEditorTab? = null
            SwingUtilities.invokeAndWait { tab = RoutineEditorTab(host, kind, name) }
            val t = tab!!
            var left = emptyList<String>(); var right = emptyList<String>(); var enabled = emptyList<Boolean>(); var selected: String? = null
            SwingUtilities.invokeAndWait { left = t.leftTabTitles(); right = t.rightTabTitles(); enabled = t.rightTabsEnabled(); selected = t.selectedTabTitle() }
            // две группы вкладок: слева редактор и сведения, справа запуск и данные запуска, недоступные до первого запуска
            assertEquals(4, left.size)
            assertEquals(listOf("Запуск", "Результаты", "Анализ", "Подробно", "План"), right)
            assertEquals(listOf(true, false, false, false, true), enabled)
            assertEquals(left.first(), selected)
            // F9 в редакторе только открывает вкладку «Запуск»
            SwingUtilities.invokeAndWait { t.onRun(); selected = t.selectedTabTitle() }
            assertEquals("Запуск", selected)
            // первые нажатия F9 ничего не запускают, пока параметры процедуры не загружены
            var perf: PerfResult? = null
            val end = System.currentTimeMillis() + 20_000
            while (perf == null && System.currentTimeMillis() < end) {
                SwingUtilities.invokeAndWait { t.onRun() }
                Thread.sleep(300)
                SwingUtilities.invokeAndWait { perf = t.lastPerf() }
            }
            val p = assertNotNull(perf, "no performance result")
            // после запуска с результатом открыты вкладки данных и выбрана «Результаты»
            SwingUtilities.invokeAndWait { enabled = t.rightTabsEnabled(); selected = t.selectedTabTitle() }
            assertEquals(listOf(true, true, true, true, true), enabled)
            assertEquals("Результаты", selected)
            // «Коммит» в шапке доступен на любой вкладке, пока открыта транзакция; после коммита недоступен
            SwingUtilities.invokeAndWait { assertTrue(t.commitEnabled()) }
            SwingUtilities.invokeAndWait { t.finishRuns(true) }
            val txEnd = System.currentTimeMillis() + 10_000
            var committed = false
            while (!committed && System.currentTimeMillis() < txEnd) { Thread.sleep(100); SwingUtilities.invokeAndWait { committed = !t.commitEnabled() } }
            assertTrue(committed, "commit button must be disabled after the commit")
            // F9 на вкладке данных возвращает на «Запуск», а не запускает заново
            SwingUtilities.invokeAndWait { t.onRun(); selected = t.selectedTabTitle() }
            assertEquals("Запуск", selected)
            // процедура или функция читает таблицу T: она есть в статистике, чтения учтены
            assertTrue(p.tables.any { it.name == "T" && it.total > 0 }, "table T missing: " + p.tables.map { it.name })
            assertTrue(p.executeMs >= 0.0 && p.fetches > 0)
            SwingUtilities.invokeAndWait { t.dispose() }
        } finally {
            db.close()
        }
    }
}
