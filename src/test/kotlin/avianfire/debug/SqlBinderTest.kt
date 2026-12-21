package avianfire.debug

import kotlin.test.Test
import kotlin.test.assertEquals

class SqlBinderTest {
    private val vars = mapOf("A" to Variable("A", "INTEGER", 5), "NAME" to Variable("NAME", "VARCHAR(10)", "x"), "Q" to Variable("Q", null, 1L))

    private fun bind(text: String, bare: Boolean, rowCount: Int = 0, cursor: Pair<String, Map<String, Any?>>? = null): BoundSql =
        SqlBinder.bind(text, { vars[it] }, rowCount, { c, f -> if (cursor != null && c == cursor.first) (f in cursor.second) to cursor.second[f] else false to null }, bare)

    @Test
    fun colonVariablesBecomeTypedParameters() {
        val b = bind("select * from t where id = :a and name = :name", bare = false)
        assertEquals("select * from t where id = CAST(? AS INTEGER) and name = CAST(? AS VARCHAR(10))", b.sql)
        assertEquals(listOf<Any?>(5, "x"), b.params)
    }

    @Test
    fun untypedVariableIsPlainParameter() {
        assertEquals("select ?", bind("select :q", bare = false).sql)
    }

    @Test
    fun bareNamesOnlyInExpressions() {
        assertEquals("a + 1", bind("a + 1", bare = false).sql)
        val b = bind("a + 1", bare = true)
        assertEquals("CAST(? AS INTEGER) + 1", b.sql)
        assertEquals(listOf<Any?>(5), b.params)
    }

    @Test
    fun columnsAndFunctionsAreNotVariables() {
        assertEquals("t.a + a(1)", bind("t.a + a(1)", bare = true).sql)
    }

    @Test
    fun stringsAndCommentsAreUntouched() {
        val b = bind("':a' || /* :a */ :a", bare = false)
        assertEquals("':a' || /* :a */ CAST(? AS INTEGER)", b.sql)
        assertEquals(1, b.params.size)
    }

    @Test
    fun rowCountAndCursorFields() {
        val b = bind("row_count + c.id", bare = true, rowCount = 3, cursor = "C" to mapOf("ID" to 7))
        assertEquals("CAST(? AS INTEGER) + ?", b.sql)
        assertEquals(listOf<Any?>(3, 7), b.params)
    }

    @Test
    fun unknownColonNamesStay() {
        assertEquals("select :zzz", bind("select :zzz", bare = false).sql)
    }
}

class SqlBinderRecordTest {
    private val scope = mapOf(
        "NEW.QTY" to Variable("NEW.QTY", "INTEGER", 5),
        "OLD.NAME" to Variable("OLD.NAME", "VARCHAR(10)", "abc"),
    )

    private fun bind(text: String, bare: Boolean = false) = SqlBinder.bind(text, { scope[it] }, 0, { _, _ -> false to null }, bare)

    @Test
    fun recordFieldsBecomeTypedParameters() {
        val b = bind("select * from t where qty = new.qty and name = :old.name and x = :y")
        assertEquals("select * from t where qty = CAST(? AS INTEGER) and name = CAST(? AS VARCHAR(10)) and x = :y", b.sql)
        assertEquals(listOf<Any?>(5, "abc"), b.params)
    }

    @Test
    fun otherDottedNamesAreLeftAlone() {
        val b = bind("select a.qty, new.other from t a")
        assertEquals("select a.qty, new.other from t a", b.sql)
        assertEquals(emptyList<Any?>(), b.params)
    }
}
