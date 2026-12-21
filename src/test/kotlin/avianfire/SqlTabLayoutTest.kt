package avianfire

import kotlin.test.Test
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
            val add = SqlTab::class.java.declaredMethods.first { it.name == "addHistory" || it.name.startsWith("addHistory$") }.apply { isAccessible = true }
            for (i in 1..5) add.invoke(tab, "12:00:0$i", i.toLong(), "result $i", "select $i from t", "full text $i")
            val model = SqlTab::class.java.getDeclaredField("historyModel").apply { isAccessible = true }.get(tab) as javax.swing.table.TableModel
            assertTrue(model.rowCount == 3)
            assertTrue(model.getValueAt(0, 2) == "result 5" && model.getValueAt(2, 2) == "result 3") // новые сверху, старые вытеснены
            SettingsStore.current.sqlHistorySize = 0
            add.invoke(tab, "12:00:09", 9L, "result 9", "select 9", "full 9")
            assertTrue(model.rowCount == 3) // при нуле новые записи не хранятся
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
