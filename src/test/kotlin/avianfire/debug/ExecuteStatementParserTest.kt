package avianfire.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExecuteStatementParserTest {
    private fun parse(s: String) = ExecuteStatementParser.parse(s)

    @Test
    fun bareVariableAndLiteralWithConcatenation() {
        assertEquals(":SQL", parse("execute statement :SQL").sql)
        val spec = parse("execute statement 'select ' || :n || ' from rdb\$database'")
        assertEquals("'select ' || :n || ' from rdb\$database'", spec.sql)
        assertTrue(spec.params.isEmpty())
    }

    @Test
    fun parenthesizedTextWithNamedParameters() {
        val spec = parse("execute statement (:SQL) (ttid := :ttid, DATEBEG:= :DATEBEG , x := f(1, 2))")
        assertEquals(":SQL", spec.sql)
        assertEquals(listOf("ttid", "DATEBEG", "x"), spec.params.map { it.name })
        assertEquals(listOf(":ttid", ":DATEBEG", "f(1, 2)"), spec.params.map { it.expr })
    }

    @Test
    fun positionalParameters() {
        val spec = parse("execute statement ('select ?, ? from rdb\$database') (1, :a + 1)")
        assertEquals(listOf<String?>(null, null), spec.params.map { it.name })
        assertEquals(listOf("1", ":a + 1"), spec.params.map { it.expr })
    }

    @Test
    fun autonomousTransaction() {
        val spec = parse("execute statement ('alter trigger ' || :t || ' inactive') WITH AUTONOMOUS TRANSACTION")
        assertTrue(spec.autonomous)
        assertEquals("'alter trigger ' || :t || ' inactive'", spec.sql)
    }

    @Test
    fun externalDataSourceWithCredentials() {
        val spec = parse("execute statement ('select 1 from t') (a := 1) on external :odbpath as user :odbuser password :odbpass")
        assertEquals(":odbpath", spec.external)
        assertEquals(":odbuser", spec.user)
        assertEquals(":odbpass", spec.password)
        assertEquals(listOf("a"), spec.params.map { it.name })
        val literal = parse("execute statement 'select 1 from t' on external data source 'srv:/db.fdb' as user 'SYSDBA' password 'masterkey' role 'R'")
        assertEquals("'select 1 from t'", literal.sql)
        assertEquals("'srv:/db.fdb'", literal.external)
        assertEquals("'R'", literal.role)
    }

    @Test
    fun brokenText() {
        assertFailsWith<PsqlParseException> { parse("execute statement") }
        assertFailsWith<PsqlParseException> { parse("execute procedure p") }
    }

    @Test
    fun externalSourceForms() {
        val a = ExternalSource.parse("srv:/data/x.fdb", "h", 3050)!!
        assertEquals(Triple("srv", 3050, "/data/x.fdb"), Triple(a.host, a.port, a.path))
        val b = ExternalSource.parse("srv/3051:db", "h", 3050)!!
        assertEquals(Triple("srv", 3051, "db"), Triple(b.host, b.port, b.path))
        val c = ExternalSource.parse("inet://srv:3052/data/x.fdb", "h", 3050)!!
        assertEquals(Triple("srv", 3052, "data/x.fdb"), Triple(c.host, c.port, c.path))
        val local = ExternalSource.parse("/var/db/x.fdb", "myhost", 3055)!!
        assertEquals(Triple("myhost", 3055, "/var/db/x.fdb"), Triple(local.host, local.port, local.path))
        val windows = ExternalSource.parse("C:\\db\\x.fdb", "myhost", 3050)!!
        assertEquals(Triple("myhost", 3050, "C:\\db\\x.fdb"), Triple(windows.host, windows.port, windows.path))
        assertNull(ExternalSource.parse("  ", "h", 1))
    }
}
