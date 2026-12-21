package avianfire

import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

class FieldDependenciesPanelTest {
    private fun panel(): FieldDependenciesPanel {
        val ctx = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(TableContext::class.java)) { _, _, _ -> null } as TableContext
        return FieldDependenciesPanel(ctx)
    }

    private val rows = listOf(
        FieldDepRow(Kind.TRIGGERS, "T1", "Триггер", "SU"),
        FieldDepRow(Kind.PROCEDURES, "P1", "Процедура", "S", es = true),
        FieldDepRow(Kind.PROCEDURES, "P2", "Процедура", "I"),
        FieldDepRow(null, "PK_X", "Первичный ключ", ""),
    )

    @Test
    fun footerCountsOperations() {
        val p = panel().apply { setRows(rows) }
        val s = p.summary()
        assertEquals(listOf("2", "1", "1", "1"), listOf(s[3], s[4], s[5], s[6]))
    }

    @Test
    fun filterLimitsFooterToChosenType() {
        val p = panel().apply { setRows(rows); filterByType("Процедура") }
        val s = p.summary()
        assertEquals(listOf("1", "0", "1", "1"), listOf(s[3], s[4], s[5], s[6]))
        p.filterByType(null)
        assertEquals("2", p.summary()[3])
    }

    @Test
    fun checkedRowsAreCountedAndOnlyProceduresAndTriggersCanBeDisabled() {
        val p = panel().apply { setRows(rows); checkAllForTest(true) }
        assert(p.summary()[1].contains("4"))
        assertEquals(listOf(true, true, true, false), rows.map { it.canDisable })
    }
}
