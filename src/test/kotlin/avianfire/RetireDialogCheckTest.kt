package avianfire

import javax.swing.JButton
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Вкладка «Проверка результатов»: значения аргументов это SQL-выражения как введены; пустое поле это NULL. */
class RetireDialogCheckTest {
    private fun <T : java.awt.Component> find(c: java.awt.Component, type: Class<T>, match: (T) -> Boolean = { true }): T? {
        if (type.isInstance(c) && match(type.cast(c))) return type.cast(c)
        if (c is java.awt.Container) for (ch in c.components) find(ch, type, match)?.let { return it }
        return null
    }

    private fun onEdt(block: () -> Unit) = SwingUtilities.invokeAndWait(block)

    @Test
    fun valuesAreSqlExpressionsAndEmptyOrNullIsATypedNull() {
        val udf = UdfInfo("B_PUT_SEGMENT", "rfunc", "B_PUT_SEGMENT", listOf("CSTRING(32767)"), "BLOB", 1, false, null)
        val plan = UdfRetirement.describe(udf, FbVersion.V3_0, null)
        val evaluated = ArrayList<String>()
        lateinit var dialog: javax.swing.JDialog
        onEdt { dialog = UdfRetireDialog.create(null, plan, RetireActions(evaluate = { sql, done -> evaluated += sql; done(Result.success(EvalResult("x", "VARCHAR(1)"))) })); dialog.pack() }
        lateinit var run: JButton
        lateinit var field: JTextField
        onEdt {
            find(dialog.contentPane, JTabbedPane::class.java)!!.selectedIndex = 2
            run = find(dialog.contentPane, JButton::class.java) { it.text == t("udf.dlg.check.run") }!!
            field = find(dialog.contentPane, JTextField::class.java) { it.toolTipText == t("udf.dlg.check.value", UdfRetireDialog.argumentExample("CSTRING(32767)")) }!!
            field.text = "'it''s'"
            run.doClick()
        }
        // выражение уходит как введено; тип ограничен только самим выражением (неявные преобразования Firebird работают)
        assertEquals("B_PUT_SEGMENT('it''s')", evaluated[0])
        assertTrue("'it''s'" in evaluated[1], evaluated[1])
        evaluated.clear()
        onEdt { field.text = "cast('2026-01-01' as timestamp)"; run.doClick() }
        assertEquals("B_PUT_SEGMENT(cast('2026-01-01' as timestamp))", evaluated[0])
        // уходит ровно то, что введено; единственное исключение: пустое поле это NULL
        for ((text, expected) in listOf("" to "B_PUT_SEGMENT(NULL)", "NULL" to "B_PUT_SEGMENT(NULL)", " null " to "B_PUT_SEGMENT(null)", "cast(NULL as varchar(5))" to "B_PUT_SEGMENT(cast(NULL as varchar(5)))", "abc" to "B_PUT_SEGMENT(abc)")) {
            evaluated.clear()
            onEdt { field.text = text; run.doClick() }
            assertEquals(expected, evaluated[0], "text=[$text]")
        }
        onEdt { dialog.dispose() }
    }
}

class NotePlacesTest {
    @Test
    fun hitsCarryLineAndSnippet() {
        val src = "begin\n  x = substr(a, b + 1, 2);\n  y = substr(a, 1, 2);\nend"
        val r = UdfRewriter(RfuncRules.rules, FbVersion.V2_5).rewrite(src, setOf("SUBSTR"))
        assertEquals(1, r.noteHits.count { it.key == "udf.note.computedStart" }, r.noteHits.joinToString { it.key }); assertEquals(2, r.noteHits.size, r.noteHits.joinToString { it.key })
        assertEquals(2, r.noteHits.first { it.key == "udf.note.computedStart" }.line)
        assertTrue("substr(a, b + 1, 2)" in r.noteHits.first { it.key == "udf.note.computedStart" }.snippet)
    }
}
