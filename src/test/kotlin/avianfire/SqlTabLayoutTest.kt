package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SqlTabLayoutTest {
    private fun contains(c: java.awt.Container, target: java.awt.Component): Boolean =
        c.components.any { it === target || (it is java.awt.Container && contains(it, target)) }

    /** Редактор текста должен быть в дереве компонентов в обоих режимах (раньше в режиме скрипта область была пустой). */
    @Test fun editorIsShownInBothModes() {
        I18n.init("ru")
        for (script in listOf(true, false)) {
            val tab: SqlTab = if (script) ScriptTab(DbEntry("x"), { null }, { null }, { _, _ -> }, { }) else QueryTab(DbEntry("x"), { null }, { null }, { _, _ -> }, { })
            assertTrue(contains(tab, tab.editor), "script=$script")
        }
    }

    /** История хранит столько записей, сколько задано в настройках, а не больше; у записи есть подробности. */
    @Test fun historyKeepsTheConfiguredNumberOfRecords() {
        I18n.init("ru")
        val old = SettingsStore.current.sqlHistorySize
        try {
            SettingsStore.current.sqlHistorySize = 3
            val tab = QueryTab(DbEntry("x"), { null }, { null }, { _, _ -> }, { })
            for (i in 1..5) tab.addHistory("12:00:0$i", i.toLong(), "result $i", "select $i from t", "full text $i")
            val model = tab.historyModel
            assertTrue(model.rowCount == 3)
            assertTrue(model.getValueAt(0, 2) == "select 5 from t" && model.getValueAt(2, 2) == "select 3 from t") // новые сверху, старые вытеснены
            SettingsStore.current.sqlHistorySize = 0
            tab.addHistory("12:00:09", 9L, "result 9", "select 9", "full 9")
            assertTrue(tab.historyModel.rowCount == 3) // при нуле новые записи не хранятся
        } finally {
            SettingsStore.current.sqlHistorySize = old
        }
    }

    /** Запись истории в ячейке одной строкой, копируется с переносами; двойной щелчок ставит запрос в начало текста, отделяет пустой строкой и выделяет. */
    @Test fun historyCopiesFullSqlAndInsertsItAtTheTopSelected() {
        I18n.init("ru")
        val old = SettingsStore.current.sqlHistorySize
        try {
            SettingsStore.current.sqlHistorySize = 5
            val tab = QueryTab(DbEntry("x"), { null }, { null }, { _, _ -> }, { })
            tab.addHistory("12:00:01", 1L, "r", "select a\nfrom t", "d")
            assertEquals("select a from t", tab.historyModel.getValueAt(0, 2))
            assertEquals("select a\nfrom t", tab.historyGrid.cellCopyText(0, 2))
            tab.editor.text = "old text"
            tab.insertHistorySql(0)
            assertEquals("select a\nfrom t\n\nold text", tab.editor.text)
            assertEquals("select a\nfrom t", tab.editor.selectedText)
        } finally {
            SettingsStore.current.sqlHistorySize = old
        }
    }

    /** «Форматировать» меняет выделенные строки (или весь текст) и отменяется одним Cmd+Z; ошибка не трогает текст. */
    @Test fun formatTextWorksOnSelectionAndUndoesInOneStep() {
        I18n.init("ru")
        val tab = QueryTab(DbEntry("x"), { null }, { null }, { _, _ -> }, { })
        val src = "select 1 from dual;\nSELECT a FROM t WHERE x = 1;\n"
        tab.editor.text = src
        tab.editor.discardAllEdits()
        val second = src.indexOf("SELECT")
        tab.editor.select(second + 2, second + 5)
        tab.formatText()
        assertTrue(tab.editor.text == "select 1 from dual;\nselect a\n  from t\n where x = 1;\n", tab.editor.text)
        tab.editor.undoLastAction()
        assertTrue(tab.editor.text == src, tab.editor.text)
        tab.editor.text = "select 'a"
        tab.editor.select(0, 0)
        tab.formatText()
        assertTrue(tab.editor.text == "select 'a")
    }
}
