package avianfire.debug

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExecuteBlockParserTest {
    private val block = """
        -- комментарий
        execute block (a integer = 3, name varchar(20) character set win1251 = 'x, y', d date = current_date, q integer = ?)
        returns (r integer, s varchar(10))
        as
          declare variable v integer;
        begin
          v = a * 2;
          r = v;
          s = 'ok';
          suspend;
        end
    """.trimIndent()

    @Test
    fun parsesHeaderAndKeepsLineNumbers() {
        val b = ExecuteBlockParser.parse(block)!!
        assertEquals(listOf("A", "NAME", "D", "Q"), b.inputs.map { it.name })
        assertEquals(listOf("integer", "varchar(20) character set win1251", "date", "integer"), b.inputs.map { it.type })
        assertEquals(listOf("3", "'x, y'", "current_date", "?"), b.inputs.map { it.default })
        assertEquals(listOf("R", "S"), b.outputs.map { it.name })
        // заголовок до AS заменён пробелами, строки те же
        assertEquals(b.display.lines().size, b.body.lines().size)
        assertTrue(b.body.lines().subList(0, 4).all { it.isBlank() } && b.body.contains("declare variable v integer;"))
        assertEquals(ProcDefLines.of(b.body), ProcDefLines.of(b.display))
    }

    @Test
    fun blockWithoutParametersAndWithTerminators() {
        val b = ExecuteBlockParser.parse("set term ^ ;\nexecute block as begin end^\nset term ; ^")!!
        assertTrue(b.inputs.isEmpty() && b.outputs.isEmpty())
        assertEquals(3, b.body.lines().size)
        PsqlParser.parse(b.body)
    }

    @Test
    fun notABlock() {
        assertNull(ExecuteBlockParser.parse("select 1 from rdb\$database"))
        assertTrue(ExecuteBlockParser.isBlock("/* c */ execute   block as begin end"))
        assertTrue(!ExecuteBlockParser.isBlock("execute procedure p"))
        assertFailsWith<PsqlParseException> { ExecuteBlockParser.parse("execute block (a integer = 1 returns (r integer) as begin end") }
        assertFailsWith<PsqlParseException> { ExecuteBlockParser.parse("execute block (a integer = 1) begin end") }
    }

    private object ProcDefLines { fun of(s: String) = s.lines().size }
}
