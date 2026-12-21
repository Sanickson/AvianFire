package avianfire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ParamSourcesTest {
    @Test
    fun defaultsGivenByExpressionAreRecognized() {
        assertTrue(ParamValues.isExpression("= current_date") && ParamValues.isExpression("DEFAULT current_timestamp") && ParamValues.isExpression("= f(1) + 2"))
        assertFalse(ParamValues.isExpression("= 5") || ParamValues.isExpression("= -2.5") || ParamValues.isExpression("= 'a b'") || ParamValues.isExpression("= null") || ParamValues.isExpression(null) || ParamValues.isExpression("= true"))
    }

    @Test
    fun valuesAreTextForInputFields() {
        assertEquals("1.50", ParamValues.text(java.math.BigDecimal("1.50")))
        assertEquals("2026-10-15 10:20:30", ParamValues.text(java.sql.Timestamp.valueOf("2026-10-15 10:20:30.123")))
        assertEquals("2026-10-15", ParamValues.text(java.sql.Date.valueOf("2026-10-15")))
        assertEquals("10:20:30", ParamValues.text(java.sql.Time.valueOf("10:20:30")))
        assertEquals(null, ParamValues.text(null))
        assertEquals(null, ParamValues.text(ByteArray(3)))
    }

    private fun param(name: String, kind: ValueKind, default: String? = null) =
        ParamInfo(name, kind.name, false, default, null, input = InputSpec(kind, if (kind == ValueKind.INTEGER) 32 else 0))

    @Test
    fun formTakesValuesFromVariablesThenFromDefaults() {
        val params = listOf(param("WHID", ValueKind.INTEGER), param("PID", ValueKind.INTEGER, "= null"), param("ACTUALDATE", ValueKind.DATE, "= current_date"), param("OTHER", ValueKind.INTEGER, "= 7"))
        val sources = listOf(ParamSource("whid", "INTEGER", "5101"), ParamSource("TMP", "INTEGER", "9"))
        // у WHID значение переменной, у PID NULL из объявления, у ACTUALDATE вычисленное выражение, у OTHER литерал
        val form = ParamForm(null, "t", params, null, null, sources, mapOf("ACTUALDATE" to "2026-10-15")) {}
        assertEquals(listOf("5101", null, "2026-10-15", "7"), form.values())
        // введённое раньше не перекрывает значение одноимённой переменной, но сохраняется у остальных
        val again = ParamForm(null, "t", params, listOf("1", "2", "2020-01-01", "3"), null, sources, emptyMap()) {}
        assertEquals(listOf("5101", "2", "2020-01-01", "3"), again.values())
    }
}
