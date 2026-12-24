package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Ход выполнения скрипта: короткий виден целиком, у длинного остаются самые долгие операторы, ошибки и события. */
class ScriptProgressTest {
    private fun tab(): ScriptTab {
        I18n.init("ru")
        return ScriptTab(DbEntry("x"), { null }, { null }, { _, _ -> }, { })
    }

    private fun ScriptTab.add(i: Int, ms: Long, failed: Boolean = false, event: Boolean = false) =
        addHistory("12:00:00", ms, "result $i", "select $i from t", "detail $i", failed, event)

    /** Запуск скрипта: записи копятся, пока он идёт, таблица строится по окончании. */
    private fun ScriptTab.run(block: ScriptTab.() -> Unit) { setRunning(true); block(); setRunning(false) }

    private fun ScriptTab.results() = (0 until historyModel.rowCount).map { historyModel.getValueAt(it, 2) as String }

    @Test fun shortScriptIsShownWhole() {
        val t = tab()
        t.run { for (i in 1..60) add(i, (i % 7).toLong()) }
        assertEquals((1..60).map { "result $it" }, t.results())
        assertTrue(t.historyDetails[4].startsWith("Оператор 5"), t.historyDetails[4])
    }

    @Test fun longScriptKeepsTheSlowestAndErrorsInExecutionOrder() {
        val t = tab()
        // 5000 быстрых операторов по 1 мс и среди них 150 долгих (101..250 мс), ошибка в середине
        val slow = (0 until 150).map { 100 + it * 33 % 5000 }.toSet()
        var n = 0
        val slowIds = ArrayList<Int>()
        t.run {
            for (i in 1..5000) {
                if (i % 33 == 0 && slowIds.size < 150) { slowIds += i; add(i, 100L + slowIds.size) } else add(i, 1)
            }
            add(5001, 7, failed = true)
            add(0, 0, event = true)
        }
        val shown = t.results()
        // 100 самых долгих из 150 долгих, ошибка и событие
        assertEquals(100 + 2, shown.size)
        val expectedSlow = slowIds.sortedByDescending { 100 + slowIds.indexOf(it) + 1 }.take(100).sorted()
        assertEquals(expectedSlow.map { "result $it" } + listOf("result 5001", "result 0"), shown)
        assertTrue(n == 0 && slow.isNotEmpty())
    }

    @Test fun fastStatementsDoNotChangeAFullList() {
        val t = tab()
        t.run { for (i in 1..100) add(i, 5) }
        val before = t.results()
        t.run { for (i in 101..100_000) add(i, 1) } // быстрее всех в списке: список не меняется
        assertEquals(before, t.results())
        t.run { add(100_001, 6) } // медленнее самых быстрых: вытесняет первый из пятимиллисекундных
        assertEquals(100, t.results().size)
        assertEquals("result 100001", t.results().last())
        assertEquals("result 2", t.results().first())
    }

    @Test fun tableStaysUntouchedWhileTheScriptRunsAndSummaryAppearsAfter() {
        val t = tab()
        t.setRunning(true)
        for (i in 1..300) t.add(i, i.toLong())
        assertEquals(0, t.historyModel.rowCount)
        t.setRunning(false)
        assertEquals(100, t.historyModel.rowCount)
        val summary = t.historyHolder.components.filterIsInstance<javax.swing.JLabel>().first()
        assertTrue(summary.isVisible && summary.text.startsWith("<html>") && summary.text.endsWith("</html>"), summary.text)
        assertTrue(summary.text.contains("<b>300</b>") && summary.text.contains("Время выполнения: <b>") && summary.text.contains("Топ 100 самых долгих операторов:"), summary.text)
    }
}
